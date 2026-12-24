import 'dart:async';
import 'dart:convert';

import 'package:connectivity_plus/connectivity_plus.dart';

import '../../capture_media/domain/capture_contracts.dart';
import '../data/local_https_transport.dart';
import '../domain/capture_session.dart';
import 'capture_session_routes.dart';

const pairingStatusPollInterval = Duration(seconds: 1);
const _httpOk = 200;
const _httpAccepted = 202;
const _httpUnauthorized = 401;
const _httpForbidden = 403;
const _httpGone = 410;

enum SessionClientStatus {
  notPaired,
  awaitingApproval,
  pairingRejected,
  pairingExpired,
  paired,
  connecting,
  connected,
  disconnected,
  sessionEnded,
  stopped,
}

class SessionPairingResult {
  const SessionPairingResult({
    required this.sessionId,
    required this.sourceId,
    required this.created,
  });

  final String sessionId;
  final String sourceId;
  final bool created;
}

class SessionProtocolException implements Exception {
  const SessionProtocolException(this.statusCode, [this.error]);

  final int statusCode;
  final String? error;
}

class PairingRejectedException implements Exception {
  const PairingRejectedException();
}

class CaptureSessionClient {
  factory CaptureSessionClient({
    required String sessionId,
    required String pairingToken,
    required LocalHttpsClient transport,
    Stream<List<ConnectivityResult>>? connectivityChanges,
    SecureTokenGenerator secureTokenGenerator = generateSecureToken,
  }) {
    return CaptureSessionClient._(
      sessionId,
      pairingToken,
      transport,
      connectivityChanges ?? Connectivity().onConnectivityChanged,
      secureTokenGenerator,
    );
  }

  CaptureSessionClient._(
    this.sessionId,
    this._pairingToken,
    this.transport,
    this._connectivityChanges,
    SecureTokenGenerator secureTokenGenerator,
  ) : _sourceCredential = secureTokenGenerator(32),
      _pairingRequestId = secureTokenGenerator(16) {
    _comparisonCode = pairingComparisonCode(
      sessionId: sessionId,
      pairingToken: _pairingToken!,
      requestId: _pairingRequestId,
    );
  }

  final String sessionId;
  final LocalHttpsClient transport;
  final Stream<List<ConnectivityResult>> _connectivityChanges;
  String? _pairingToken;
  String? _sourceCredential;
  final String _pairingRequestId;
  late final String _comparisonCode;
  Future<SessionPairingResult>? _pairingInFlight;
  String? _sourceId;
  Timer? _heartbeatTimer;
  Timer? _connectivityRetryTimer;
  StreamSubscription<List<ConnectivityResult>>? _connectivitySubscription;
  void Function(SessionClientStatus status)? _onStatusChanged;
  SessionClientStatus _status = SessionClientStatus.notPaired;
  bool _heartbeatEnabled = false;
  bool _heartbeatInProgress = false;
  bool _immediateRetryPending = false;
  bool? _previouslyHadWifi;
  int _retryIndex = 0;
  int _heartbeatGeneration = 0;
  bool _closed = false;

  String? get sourceId => _sourceId;
  SessionClientStatus get status => _status;
  String get comparisonCode => _comparisonCode;

  CaptureSessionBinding? get transferBinding {
    final source = _sourceId;
    if (_closed || source == null || _sourceCredential == null) return null;
    return CaptureSessionBinding(sessionId: sessionId, sourceId: source);
  }

  bool isTransferBindingActive(CaptureSessionBinding binding) {
    final active = transferBinding;
    return active != null &&
        active.sessionId == binding.sessionId &&
        active.sourceId == binding.sourceId;
  }

  Future<LocalTransportResponse> sendCaptureBinary({
    required CaptureMetadata metadata,
    CapturePhotoProfile photoProfile = CapturePhotoProfile.standard,
    required Stream<List<int>> body,
    Future<void>? cancellation,
  }) {
    final credential = _sourceCredential;
    if (_closed || credential == null || _sourceId == null) {
      throw StateError('La sessione di trasferimento non è attiva.');
    }
    return transport.sendStream(
      method: 'PUT',
      path: '$captureUploadPrefix${metadata.captureId.value}',
      headers: {
        'authorization': 'Bearer $credential',
        'content-type': metadata.mimeType,
        'x-capture-device-id': metadata.deviceId.value,
        'x-capture-sequence': metadata.sequence.toString(),
        'x-captured-at': metadata.capturedAt.toIso8601String(),
        'x-capture-sha256': metadata.sha256,
        'x-capture-profile': photoProfile.storageValue,
      },
      contentLength: metadata.byteLength,
      body: body,
      timeout: localHttpsUploadTimeout,
      cancellation: cancellation,
    );
  }

  Future<SessionPairingResult> pair({
    void Function(SessionClientStatus status)? onStatusChanged,
  }) {
    if (_closed) return Future.error(StateError('Session client is closed.'));
    if (onStatusChanged != null) _onStatusChanged = onStatusChanged;
    final pairedSourceId = _sourceId;
    if (pairedSourceId != null) {
      _setStatus(SessionClientStatus.paired);
      return Future.value(
        SessionPairingResult(
          sessionId: sessionId,
          sourceId: pairedSourceId,
          created: false,
        ),
      );
    }
    final inFlight = _pairingInFlight;
    if (inFlight != null) return inFlight;

    final attempt = _performPair();
    _pairingInFlight = attempt;
    return attempt.whenComplete(() {
      if (identical(_pairingInFlight, attempt)) _pairingInFlight = null;
    });
  }

  Future<void> sendHeartbeat() async {
    if (_closed) throw StateError('Session client is closed.');
    final sourceId = _sourceId;
    if (sourceId == null) throw StateError('Pair before sending a heartbeat.');
    final credential = _sourceCredential;
    if (credential == null) {
      throw StateError('Session credentials were revoked.');
    }
    final response = await transport.send(
      method: 'POST',
      path: heartbeatPath,
      headers: {'authorization': 'Bearer $credential'},
      timeout: localHttpsHeartbeatTimeout,
      body: utf8.encode(
        jsonEncode({'sessionId': sessionId, 'sourceId': sourceId}),
      ),
    );
    if (response.statusCode != 200) {
      throw SessionProtocolException(response.statusCode);
    }
    final body = _decodeResponse(response.body);
    if (body?['sessionId'] != sessionId || body?['sourceId'] != sourceId) {
      throw const FormatException('Unexpected heartbeat response.');
    }
  }

  void startHeartbeats({
    required void Function(SessionClientStatus status) onStatusChanged,
  }) {
    if (_closed) throw StateError('Session client is closed.');
    if (_sourceId == null) throw StateError('Pair before starting heartbeats.');
    if (_heartbeatEnabled) throw StateError('Heartbeats are already running.');
    _heartbeatEnabled = true;
    _onStatusChanged = onStatusChanged;
    _retryIndex = 0;
    _heartbeatGeneration++;
    _setStatus(SessionClientStatus.connecting);
    final generation = _heartbeatGeneration;
    _listenForConnectivityChanges(generation);
    unawaited(_heartbeatTick(generation));
  }

  void stopHeartbeats() {
    _heartbeatEnabled = false;
    _heartbeatGeneration++;
    _heartbeatTimer?.cancel();
    _heartbeatTimer = null;
    _connectivityRetryTimer?.cancel();
    _connectivityRetryTimer = null;
    _immediateRetryPending = false;
    _previouslyHadWifi = null;
    unawaited(_connectivitySubscription?.cancel());
    _connectivitySubscription = null;
    _onStatusChanged = null;
    _setStatus(SessionClientStatus.stopped);
  }

  void onAppResumed() => _requestImmediateHeartbeat();

  void close() {
    if (_closed) return;
    stopHeartbeats();
    _closed = true;
    _pairingToken = null;
    _sourceCredential = null;
    transport.close();
  }

  Future<SessionPairingResult> _performPair() async {
    final pairingToken = _pairingToken;
    final sourceCredential = _sourceCredential;
    if (pairingToken == null || sourceCredential == null) {
      throw StateError('Session credentials are unavailable.');
    }
    final response = await transport.send(
      method: 'POST',
      path: pairingPath,
      headers: {'authorization': 'Bearer $pairingToken'},
      body: utf8.encode(
        jsonEncode({
          'sessionId': sessionId,
          'requestId': _pairingRequestId,
          'sourceCredential': sourceCredential,
        }),
      ),
    );
    if (response.statusCode == _httpAccepted) {
      _validatePairingRequestResponse(response.body);
      _setStatus(SessionClientStatus.awaitingApproval);
      return _waitForApproval();
    }
    if (response.statusCode == _httpForbidden) {
      _clearPairingSecrets();
      _setStatus(SessionClientStatus.pairingRejected);
      throw const PairingRejectedException();
    }
    if (response.statusCode == _httpGone ||
        response.statusCode == _httpUnauthorized) {
      _clearPairingSecrets();
      _setStatus(SessionClientStatus.pairingExpired);
    }
    if (response.statusCode != _httpOk) {
      throw SessionProtocolException(
        response.statusCode,
        _decodeResponse(response.body)?['error'] as String?,
      );
    }
    return _acceptPairingResponse(response.body);
  }

  Future<SessionPairingResult> _waitForApproval() async {
    final stopwatch = Stopwatch()..start();
    while (stopwatch.elapsed < pairingRequestLifetime) {
      if (_closed) throw StateError('Session client is closed.');
      await Future<void>.delayed(pairingStatusPollInterval);
      if (_closed) throw StateError('Session client is closed.');

      final sourceCredential = _sourceCredential;
      if (sourceCredential == null) {
        throw StateError('Pairing credentials are unavailable.');
      }
      final response = await transport.send(
        method: 'POST',
        path: pairingStatusPath,
        headers: {'authorization': 'Bearer $sourceCredential'},
        body: utf8.encode(
          jsonEncode({'sessionId': sessionId, 'requestId': _pairingRequestId}),
        ),
      );
      if (response.statusCode == _httpAccepted) {
        _validatePairingRequestResponse(response.body);
        continue;
      }
      if (response.statusCode == _httpForbidden) {
        _clearPairingSecrets();
        _setStatus(SessionClientStatus.pairingRejected);
        throw const PairingRejectedException();
      }
      if (response.statusCode == _httpGone ||
          response.statusCode == _httpUnauthorized) {
        _clearPairingSecrets();
        _setStatus(SessionClientStatus.pairingExpired);
      }
      if (response.statusCode != _httpOk) {
        throw SessionProtocolException(
          response.statusCode,
          _decodeResponse(response.body)?['error'] as String?,
        );
      }
      return _acceptPairingResponse(response.body);
    }

    _clearPairingSecrets();
    _setStatus(SessionClientStatus.pairingExpired);
    throw const SessionProtocolException(_httpGone, 'pairing_expired');
  }

  SessionPairingResult _acceptPairingResponse(List<int> responseBody) {
    final body = _decodeResponse(responseBody);
    final responseSessionId = body?['sessionId'];
    final responseRequestId = body?['requestId'];
    final responseSourceId = body?['sourceId'];
    if (responseSessionId != sessionId ||
        responseRequestId != _pairingRequestId ||
        responseSourceId is! String ||
        !responseSourceId.startsWith('source_')) {
      throw const FormatException('Unexpected pairing response.');
    }
    _sourceId = responseSourceId;
    _pairingToken = null;
    _setStatus(SessionClientStatus.paired);
    return SessionPairingResult(
      sessionId: sessionId,
      sourceId: responseSourceId,
      created: body?['created'] == true,
    );
  }

  void _validatePairingRequestResponse(List<int> responseBody) {
    final body = _decodeResponse(responseBody);
    if (body?['sessionId'] != sessionId ||
        body?['requestId'] != _pairingRequestId ||
        body?['status'] != 'pending') {
      throw const FormatException('Unexpected pairing request response.');
    }
  }

  void _clearPairingSecrets() {
    _pairingToken = null;
    _sourceCredential = null;
  }

  Future<void> _heartbeatTick(int generation) async {
    if (!_heartbeatEnabled ||
        generation != _heartbeatGeneration ||
        _heartbeatInProgress) {
      return;
    }
    _heartbeatInProgress = true;
    try {
      await sendHeartbeat();
      if (!_isHeartbeatGenerationActive(generation)) return;
      _retryIndex = 0;
      _setStatus(SessionClientStatus.connected);
      _scheduleHeartbeat(sourceHeartbeatInterval);
    } on SessionProtocolException catch (error) {
      if (!_isHeartbeatGenerationActive(generation)) return;
      if (error.statusCode == 401 || error.statusCode == 410) {
        _heartbeatEnabled = false;
        _heartbeatGeneration++;
        _heartbeatTimer?.cancel();
        _heartbeatTimer = null;
        _connectivityRetryTimer?.cancel();
        _connectivityRetryTimer = null;
        unawaited(_connectivitySubscription?.cancel());
        _connectivitySubscription = null;
        _sourceCredential = null;
        _setStatus(SessionClientStatus.sessionEnded);
        return;
      }
      _scheduleRetry();
    } on Exception {
      if (!_isHeartbeatGenerationActive(generation)) return;
      _scheduleRetry();
    } finally {
      _heartbeatInProgress = false;
      if (!_heartbeatEnabled) {
        _immediateRetryPending = false;
      } else if (generation != _heartbeatGeneration) {
        unawaited(_heartbeatTick(_heartbeatGeneration));
      } else if (_immediateRetryPending &&
          _status == SessionClientStatus.disconnected) {
        _immediateRetryPending = false;
        _heartbeatTimer?.cancel();
        _heartbeatTimer = null;
        unawaited(_heartbeatTick(generation));
      } else {
        _immediateRetryPending = false;
      }
    }
  }

  void _scheduleHeartbeat(Duration delay) {
    _heartbeatTimer?.cancel();
    final generation = _heartbeatGeneration;
    _heartbeatTimer = Timer(delay, () => unawaited(_heartbeatTick(generation)));
  }

  void _scheduleRetry() {
    _setStatus(SessionClientStatus.disconnected);
    final retryDelay =
        _retryDelays[_retryIndex < _retryDelays.length
            ? _retryIndex
            : _retryDelays.length - 1];
    if (_retryIndex < _retryDelays.length - 1) _retryIndex++;
    _scheduleHeartbeat(retryDelay);
  }

  bool _isHeartbeatGenerationActive(int generation) =>
      _heartbeatEnabled && generation == _heartbeatGeneration;

  void _listenForConnectivityChanges(int generation) {
    _connectivitySubscription = _connectivityChanges.listen(
      (results) => _onConnectivityChanged(results, generation),
      onError: (Object error, StackTrace stackTrace) {
        if (!_isHeartbeatGenerationActive(generation)) return;
        _setStatus(SessionClientStatus.disconnected);
        _scheduleRetry();
      },
    );
  }

  void _onConnectivityChanged(
    List<ConnectivityResult> results,
    int generation,
  ) {
    if (!_isHeartbeatGenerationActive(generation)) return;
    final hasWifi = results.contains(ConnectivityResult.wifi);
    final hadWifi = _previouslyHadWifi;
    _previouslyHadWifi = hasWifi;
    if (!hasWifi || hadWifi != false) return;

    _connectivityRetryTimer?.cancel();
    _connectivityRetryTimer = Timer(
      const Duration(milliseconds: 400),
      () => _requestImmediateHeartbeat(generation),
    );
  }

  void _requestImmediateHeartbeat([int? generation]) {
    final activeGeneration = generation ?? _heartbeatGeneration;
    if (!_isHeartbeatGenerationActive(activeGeneration)) return;
    _connectivityRetryTimer?.cancel();
    _connectivityRetryTimer = null;
    _heartbeatTimer?.cancel();
    _heartbeatTimer = null;
    if (_heartbeatInProgress) {
      _immediateRetryPending = true;
      return;
    }
    unawaited(_heartbeatTick(activeGeneration));
  }

  void _setStatus(SessionClientStatus status) {
    _status = status;
    _onStatusChanged?.call(status);
  }

  static const _retryDelays = [
    Duration(seconds: 2),
    Duration(seconds: 3),
    Duration(seconds: 5),
    Duration(seconds: 8),
    Duration(seconds: 10),
  ];
}

Map<String, dynamic>? _decodeResponse(List<int> bytes) {
  try {
    final decoded = jsonDecode(utf8.decode(bytes));
    return decoded is Map<String, dynamic> ? decoded : null;
  } on FormatException {
    return null;
  }
}
