import 'dart:async';
import 'dart:convert';
import 'dart:math';

import 'package:crypto/crypto.dart';

const pairingTokenLifetime = Duration(minutes: 2);
const pairingRequestLifetime = Duration(seconds: 60);
const sourceHeartbeatInterval = Duration(seconds: 5);
const sourceDisconnectTimeout = Duration(seconds: 15);

typedef SecureTokenGenerator = String Function(int byteLength);

String generateSecureToken(int byteLength) {
  if (byteLength <= 0) {
    throw ArgumentError.value(byteLength, 'byteLength', 'Must be positive.');
  }
  final random = Random.secure();
  final bytes = List<int>.generate(byteLength, (_) => random.nextInt(256));
  return base64Url.encode(bytes).replaceAll('=', '');
}

String _digest(String token) => sha256.convert(utf8.encode(token)).toString();

bool _isEncodedToken(String token, int expectedByteLength) {
  if (token.isEmpty || !RegExp(r'^[A-Za-z0-9_-]+$').hasMatch(token)) {
    return false;
  }
  try {
    final padding = '=' * ((4 - token.length % 4) % 4);
    final bytes = base64Url.decode('$token$padding');
    return bytes.length == expectedByteLength &&
        base64Url.encode(bytes).replaceAll('=', '') == token;
  } on FormatException {
    return false;
  }
}

enum PairingFailure {
  sessionTerminated,
  invalidPairingToken,
  pairingTokenExpired,
  wrongSession,
  invalidRequest,
  pairingAlreadyUsed,
  sourceCredentialAlreadyAssociated,
  pairingRequestNotFound,
  pairingRequestExpired,
  pairingRequestAlreadyDecided,
}

enum PairingRequestStatus { pending, approved, rejected, expired }

enum SourceConnectionStatus { awaitingHeartbeat, connected, disconnected }

class PairingOffer {
  const PairingOffer({
    required this.sessionId,
    required this.token,
    required this.validFor,
  });

  final String sessionId;

  /// Secret material. Do not log or persist this value.
  final String token;
  final Duration validFor;
}

class CaptureSessionStart {
  const CaptureSessionStart({
    required this.session,
    required this.initialPairingOffer,
  });

  final CaptureSession session;
  final PairingOffer initialPairingOffer;
}

class PairingRequestSnapshot {
  const PairingRequestSnapshot({
    required this.requestId,
    required this.status,
    required this.comparisonCode,
    required this.validFor,
    this.sourceId,
  });

  final String requestId;
  final PairingRequestStatus status;
  final String comparisonCode;
  final Duration validFor;
  final String? sourceId;
}

class PairingRequestOutcome {
  const PairingRequestOutcome.created(this.request)
    : created = true,
      failure = null;
  const PairingRequestOutcome.replayed(this.request)
    : created = false,
      failure = null;
  const PairingRequestOutcome.failed(this.failure)
    : request = null,
      created = false;

  final PairingRequestSnapshot? request;
  final bool created;
  final PairingFailure? failure;

  bool get succeeded => request != null;
}

class SourceSnapshot {
  const SourceSnapshot({
    required this.sourceId,
    required this.status,
    required this.lastHeartbeatElapsed,
  });

  final String sourceId;
  final SourceConnectionStatus status;
  final Duration? lastHeartbeatElapsed;
}

class PairingTokenGrant {
  const PairingTokenGrant._(this._sessionId, this._tokenDigest);

  final String _sessionId;
  final String _tokenDigest;
}

class SourceCredentialGrant {
  const SourceCredentialGrant._(
    this._sessionId,
    this._sourceId,
    this._credentialDigest,
  );

  final String _sessionId;
  final String _sourceId;
  final String _credentialDigest;
}

class CaptureTransferGrant {
  const CaptureTransferGrant._(
    this._sessionId,
    this._sourceId,
    this._credentialDigest,
  );

  final String _sessionId;
  final String _sourceId;
  final String _credentialDigest;

  String get sourceId => _sourceId;
}

class PairingStatusGrant {
  const PairingStatusGrant._(
    this._sessionId,
    this._requestId,
    this._credentialDigest,
  );

  final String _sessionId;
  final String _requestId;
  final String _credentialDigest;
}

String pairingComparisonCode({
  required String sessionId,
  required String pairingToken,
  required String requestId,
}) {
  return _comparisonCode(_digest(pairingToken), sessionId, requestId);
}

String _comparisonCode(String tokenDigest, String sessionId, String requestId) {
  final digestBytes = List<int>.generate(
    tokenDigest.length ~/ 2,
    (index) =>
        int.parse(tokenDigest.substring(index * 2, index * 2 + 2), radix: 16),
  );
  final mac = Hmac(
    sha256,
    digestBytes,
  ).convert(utf8.encode('$sessionId:$requestId')).bytes;
  final value = (mac[0] << 24) | (mac[1] << 16) | (mac[2] << 8) | mac[3];
  return (value % 1000000).toString().padLeft(6, '0');
}

class CaptureSession {
  CaptureSession._({
    required this.sessionId,
    required this._elapsed,
    required this._secureTokenGenerator,
  });

  static CaptureSessionStart start({
    SecureTokenGenerator secureTokenGenerator = generateSecureToken,
    Duration Function()? elapsed,
  }) {
    final stopwatch = Stopwatch()..start();
    final clock = elapsed ?? (() => stopwatch.elapsed);
    final session = CaptureSession._(
      sessionId: secureTokenGenerator(16),
      elapsed: clock,
      secureTokenGenerator: secureTokenGenerator,
    );
    return CaptureSessionStart(
      session: session,
      initialPairingOffer: session.createPairingOffer(),
    );
  }

  final String sessionId;
  final Duration Function() _elapsed;
  final SecureTokenGenerator _secureTokenGenerator;
  final Map<String, _PairingRecord> _pairingTokens = {};
  final Map<String, _PairingRecord> _pairingRequests = {};
  final Map<String, String> _requestIdByCredentialDigest = {};
  final Map<String, _SourceRecord> _sources = {};
  final Map<String, String> _sourceIdByCredentialDigest = {};
  Future<void> _mutationTail = Future<void>.value();
  bool _isTerminated = false;

  bool get isActive => !_isTerminated;

  List<SourceSnapshot> get sources => List.unmodifiable(
    _sources.values.map(
      (record) => SourceSnapshot(
        sourceId: record.sourceId,
        status: _statusFor(record),
        lastHeartbeatElapsed: record.lastHeartbeatElapsed,
      ),
    ),
  );

  List<PairingRequestSnapshot> get pendingPairingRequests {
    final now = _elapsed();
    _expirePendingRequests(now);
    _purgeExpiredRecords(now);
    return List.unmodifiable(
      _pairingRequests.values
          .where((record) => record.status == PairingRequestStatus.pending)
          .map((record) => _snapshot(record, now)),
    );
  }

  PairingOffer createPairingOffer() {
    if (_isTerminated) {
      throw StateError(
        'Cannot create a pairing offer for a terminated session.',
      );
    }

    final now = _elapsed();
    _expirePendingRequests(now);
    _purgeExpiredRecords(now);

    late String token;
    late String digest;
    do {
      token = _secureTokenGenerator(32);
      digest = _digest(token);
    } while (_pairingTokens.containsKey(digest));

    _pairingTokens[digest] = _PairingRecord(
      tokenDigest: digest,
      expiresAt: now + pairingTokenLifetime,
    );
    return PairingOffer(
      sessionId: sessionId,
      token: token,
      validFor: pairingTokenLifetime,
    );
  }

  PairingTokenGrant? authorizePairingToken(String token) {
    if (_isTerminated || !_isEncodedToken(token, 32)) return null;
    final tokenDigest = _digest(token);
    final record = _pairingTokens[tokenDigest];
    final now = _elapsed();
    if (record == null ||
        (record.requestId == null && now >= record.expiresAt) ||
        (record.requestId != null && now >= record.retainedUntil!)) {
      return null;
    }
    return PairingTokenGrant._(sessionId, tokenDigest);
  }

  PairingStatusGrant? authorizePairingStatus(String credential) {
    if (_isTerminated || !_isEncodedToken(credential, 32)) return null;
    final credentialDigest = _digest(credential);
    final requestId = _requestIdByCredentialDigest[credentialDigest];
    if (requestId == null) return null;
    final record = _pairingRequests[requestId];
    if (record == null ||
        record.sourceCredentialDigest != credentialDigest ||
        _elapsed() >= record.retainedUntil!) {
      return null;
    }
    return PairingStatusGrant._(sessionId, requestId, credentialDigest);
  }

  SourceCredentialGrant? authorizeSourceCredential(String credential) {
    if (_isTerminated || !_isEncodedToken(credential, 32)) return null;
    final sourceId = _sourceIdByCredentialDigest[_digest(credential)];
    if (sourceId == null || !_sources.containsKey(sourceId)) return null;
    return SourceCredentialGrant._(sessionId, sourceId, _digest(credential));
  }

  CaptureTransferGrant? authorizeCaptureTransfer(String credential) {
    final sourceGrant = authorizeSourceCredential(credential);
    if (sourceGrant == null) return null;
    final source = _sources[sourceGrant._sourceId];
    if (source?.captureTransferGranted != true) return null;
    return CaptureTransferGrant._(
      sourceGrant._sessionId,
      sourceGrant._sourceId,
      sourceGrant._credentialDigest,
    );
  }

  bool isCaptureTransferGrantActive(CaptureTransferGrant grant) {
    if (_isTerminated || grant._sessionId != sessionId) return false;
    final source = _sources[grant._sourceId];
    return source != null &&
        source.captureTransferGranted &&
        source.credentialDigest == grant._credentialDigest;
  }

  /// Revokes only image-transfer permission while preserving source
  /// authentication and heartbeat for this active session.
  bool revokeCaptureTransferGrant(String sourceId) {
    final source = _sources[sourceId];
    if (_isTerminated || source == null) return false;
    source.captureTransferGranted = false;
    return true;
  }

  Future<PairingRequestOutcome> requestPairing({
    required PairingTokenGrant grant,
    required String requestSessionId,
    required String requestId,
    required String sourceCredential,
  }) {
    return _serialize(() {
      if (_isTerminated) {
        return const PairingRequestOutcome.failed(
          PairingFailure.sessionTerminated,
        );
      }
      if (grant._sessionId != sessionId) {
        return const PairingRequestOutcome.failed(
          PairingFailure.invalidPairingToken,
        );
      }
      if (requestSessionId != sessionId) {
        return const PairingRequestOutcome.failed(PairingFailure.wrongSession);
      }
      if (!_isEncodedToken(requestId, 16) ||
          !_isEncodedToken(sourceCredential, 32)) {
        return const PairingRequestOutcome.failed(
          PairingFailure.invalidRequest,
        );
      }

      final now = _elapsed();
      _expirePendingRequests(now);
      _purgeExpiredRecords(now);
      final record = _pairingTokens[grant._tokenDigest];
      if (record == null) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingTokenExpired,
        );
      }

      final credentialDigest = _digest(sourceCredential);
      if (record.isConsumed) {
        if (record.requestId == requestId &&
            record.sourceCredentialDigest == credentialDigest) {
          final request = _pairingRequests[requestId];
          return request == null
              ? const PairingRequestOutcome.failed(
                  PairingFailure.invalidPairingToken,
                )
              : PairingRequestOutcome.replayed(_snapshot(request, now));
        }
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingAlreadyUsed,
        );
      }
      if (now >= record.expiresAt) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingTokenExpired,
        );
      }
      if (_requestIdByCredentialDigest.containsKey(credentialDigest) ||
          _sourceIdByCredentialDigest.containsKey(credentialDigest) ||
          _pairingRequests.containsKey(requestId)) {
        return const PairingRequestOutcome.failed(
          PairingFailure.sourceCredentialAlreadyAssociated,
        );
      }

      record
        ..requestId = requestId
        ..sourceCredentialDigest = credentialDigest
        ..requestExpiresAt = now + pairingRequestLifetime
        ..retainedUntil = now + pairingRequestLifetime * 2
        ..status = PairingRequestStatus.pending;
      _pairingRequests[requestId] = record;
      _requestIdByCredentialDigest[credentialDigest] = requestId;
      return PairingRequestOutcome.created(_snapshot(record, now));
    });
  }

  Future<PairingRequestOutcome> approvePairingRequest(String requestId) {
    return _serialize(() {
      final now = _elapsed();
      _expirePendingRequests(now);
      final record = _pairingRequests[requestId];
      if (record == null) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestNotFound,
        );
      }
      if (record.status == PairingRequestStatus.expired) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestExpired,
        );
      }
      if (record.status != PairingRequestStatus.pending) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestAlreadyDecided,
        );
      }

      late String sourceId;
      do {
        sourceId = 'source_${_secureTokenGenerator(16)}';
      } while (_sources.containsKey(sourceId));
      final credentialDigest = record.sourceCredentialDigest!;
      record
        ..sourceId = sourceId
        ..status = PairingRequestStatus.approved;
      _sources[sourceId] = _SourceRecord(
        sourceId: sourceId,
        credentialDigest: credentialDigest,
      );
      _sourceIdByCredentialDigest[credentialDigest] = sourceId;
      return PairingRequestOutcome.created(_snapshot(record, now));
    });
  }

  Future<PairingRequestOutcome> rejectPairingRequest(String requestId) {
    return _serialize(() {
      final now = _elapsed();
      _expirePendingRequests(now);
      final record = _pairingRequests[requestId];
      if (record == null) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestNotFound,
        );
      }
      if (record.status == PairingRequestStatus.expired) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestExpired,
        );
      }
      if (record.status != PairingRequestStatus.pending) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestAlreadyDecided,
        );
      }
      record.status = PairingRequestStatus.rejected;
      return PairingRequestOutcome.created(_snapshot(record, now));
    });
  }

  Future<PairingRequestOutcome> pairingStatus({
    required PairingStatusGrant grant,
    required String requestSessionId,
    required String requestId,
  }) {
    return _serialize(() {
      if (_isTerminated || grant._sessionId != sessionId) {
        return const PairingRequestOutcome.failed(
          PairingFailure.sessionTerminated,
        );
      }
      if (requestSessionId != sessionId) {
        return const PairingRequestOutcome.failed(PairingFailure.wrongSession);
      }
      if (requestId != grant._requestId) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestNotFound,
        );
      }
      final record = _pairingRequests[grant._requestId];
      if (record == null ||
          record.sourceCredentialDigest != grant._credentialDigest) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestNotFound,
        );
      }
      final now = _elapsed();
      if (now >= record.retainedUntil!) {
        return const PairingRequestOutcome.failed(
          PairingFailure.pairingRequestNotFound,
        );
      }
      _expirePendingRequests(now);
      return PairingRequestOutcome.replayed(_snapshot(record, now));
    });
  }

  Future<bool> recordHeartbeat({
    required SourceCredentialGrant grant,
    required String requestSessionId,
    required String sourceId,
  }) {
    return _serialize(() {
      if (_isTerminated ||
          grant._sessionId != sessionId ||
          requestSessionId != sessionId ||
          grant._sourceId != sourceId) {
        return false;
      }
      final source = _sources[sourceId];
      if (source == null ||
          source.credentialDigest != grant._credentialDigest) {
        return false;
      }
      source.lastHeartbeatElapsed = _elapsed();
      return true;
    });
  }

  Future<void> terminate() {
    return _serialize(() {
      if (_isTerminated) return;
      _isTerminated = true;
      _pairingTokens.clear();
      _pairingRequests.clear();
      _requestIdByCredentialDigest.clear();
      _sources.clear();
      _sourceIdByCredentialDigest.clear();
    });
  }

  void _expirePendingRequests(Duration now) {
    for (final record in _pairingRequests.values) {
      if (record.status == PairingRequestStatus.pending &&
          now >= record.requestExpiresAt!) {
        record.status = PairingRequestStatus.expired;
      }
    }
  }

  void _purgeExpiredRecords(Duration now) {
    final expired = _pairingTokens.values.where((record) {
      if (record.requestId == null) return now >= record.expiresAt;
      return now >= record.retainedUntil!;
    }).toList();
    for (final record in expired) {
      _pairingTokens.removeWhere((_, value) => identical(value, record));
      final requestId = record.requestId;
      if (requestId != null) {
        _pairingRequests.remove(requestId);
        final credentialDigest = record.sourceCredentialDigest;
        if (credentialDigest != null) {
          _requestIdByCredentialDigest.remove(credentialDigest);
        }
      }
    }
  }

  PairingRequestSnapshot _snapshot(_PairingRecord record, Duration now) {
    final status = record.status!;
    final validFor = status == PairingRequestStatus.pending
        ? record.requestExpiresAt! - now
        : Duration.zero;
    return PairingRequestSnapshot(
      requestId: record.requestId!,
      status: status,
      comparisonCode: _comparisonCode(
        record.tokenDigest,
        sessionId,
        record.requestId!,
      ),
      validFor: validFor.isNegative ? Duration.zero : validFor,
      sourceId: record.sourceId,
    );
  }

  SourceConnectionStatus _statusFor(_SourceRecord record) {
    final lastHeartbeat = record.lastHeartbeatElapsed;
    if (lastHeartbeat == null) return SourceConnectionStatus.awaitingHeartbeat;
    if (_elapsed() - lastHeartbeat >= sourceDisconnectTimeout) {
      return SourceConnectionStatus.disconnected;
    }
    return SourceConnectionStatus.connected;
  }

  Future<T> _serialize<T>(FutureOr<T> Function() action) {
    final previous = _mutationTail;
    final release = Completer<void>();
    _mutationTail = release.future;

    return () async {
      await previous;
      try {
        return await action();
      } finally {
        release.complete();
      }
    }();
  }
}

class _PairingRecord {
  _PairingRecord({required this.tokenDigest, required this.expiresAt});

  final String tokenDigest;
  final Duration expiresAt;
  String? requestId;
  String? sourceCredentialDigest;
  Duration? requestExpiresAt;
  Duration? retainedUntil;
  PairingRequestStatus? status;
  String? sourceId;

  bool get isConsumed => requestId != null;
}

class _SourceRecord {
  _SourceRecord({required this.sourceId, required this.credentialDigest});

  final String sourceId;
  final String credentialDigest;
  bool captureTransferGranted = true;
  Duration? lastHeartbeatElapsed;
}
