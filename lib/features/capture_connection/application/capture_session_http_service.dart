import 'dart:async';
import 'dart:convert';
import 'dart:io';

import '../../capture_media/application/capture_performance_diagnostics.dart';
import '../../capture_media/data/capture_inbox_store.dart';
import '../../capture_media/domain/capture_contracts.dart';
import '../data/local_https_transport.dart';
import '../domain/capture_session.dart';
import 'capture_session_routes.dart';

class CaptureSessionHttpService {
  const CaptureSessionHttpService(this.session, {this.captureInboxStore});

  final CaptureSession session;
  final CaptureInboxStore? captureInboxStore;

  Future<LocalRequestAuthorization> authorize(
    LocalTransportRequestContext request,
  ) async {
    if (_isCaptureNamespace(request.path)) {
      final bearer = _parseBearer(request.authorizationHeader);
      if (bearer == null) return const LocalRequestAuthorization.deny();
      if (session.authorizeSourceCredential(bearer) == null) {
        return const LocalRequestAuthorization.deny();
      }
      final grant = session.authorizeCaptureTransfer(bearer);
      if (grant == null) {
        return const LocalRequestAuthorization.deny(statusCode: 403);
      }
      return LocalRequestAuthorization.allow(
        context: grant,
        streamBody: request.method == 'PUT',
      );
    }
    if (request.method != 'POST') {
      return const LocalRequestAuthorization.deny();
    }
    final bearer = _parseBearer(request.authorizationHeader);
    if (bearer == null) return const LocalRequestAuthorization.deny();

    if (request.path == pairingPath) {
      final grant = session.authorizePairingToken(bearer);
      return grant == null
          ? const LocalRequestAuthorization.deny()
          : LocalRequestAuthorization.allow(context: grant);
    }
    if (request.path == pairingStatusPath) {
      final grant = session.authorizePairingStatus(bearer);
      return grant == null
          ? const LocalRequestAuthorization.deny()
          : LocalRequestAuthorization.allow(context: grant);
    }
    if (request.path == heartbeatPath) {
      final grant = session.authorizeSourceCredential(bearer);
      return grant == null
          ? const LocalRequestAuthorization.deny()
          : LocalRequestAuthorization.allow(context: grant);
    }
    final authenticatedSource = session.authorizeSourceCredential(bearer);
    if (authenticatedSource == null) {
      return const LocalRequestAuthorization.deny();
    }
    final sourceGrant = session.authorizeCaptureTransfer(bearer);
    if (sourceGrant != null) {
      return LocalRequestAuthorization.allow(context: sourceGrant);
    }
    return const LocalRequestAuthorization.deny(statusCode: 403);
  }

  Future<LocalTransportResponse> handle(LocalTransportRequest request) async {
    if (_isCaptureNamespace(request.path)) {
      return _jsonResponse(HttpStatus.methodNotAllowed, {
        'error': 'method_not_allowed',
      });
    }
    if (request.method != 'POST') {
      return _jsonResponse(HttpStatus.methodNotAllowed, {'error': 'method'});
    }
    if (request.path == pairingPath) return _pair(request);
    if (request.path == pairingStatusPath) return _pairingStatus(request);
    if (request.path == heartbeatPath) return _heartbeat(request);
    return _jsonResponse(HttpStatus.notFound, {'error': 'not_found'});
  }

  Future<LocalTransportResponse> handleStreaming(
    LocalTransportStreamRequest request,
  ) async {
    final diagnostics = CapturePerformanceDiagnostics.instance;
    diagnostics.beginHostReceive();
    final metadataWatch = Stopwatch()..start();
    if (request.method != 'PUT') {
      return _jsonResponse(HttpStatus.methodNotAllowed, {
        'error': 'method_not_allowed',
      });
    }
    final grant = request.authorizationContext;
    if (grant is! CaptureTransferGrant) {
      return _jsonResponse(HttpStatus.unauthorized, {'error': 'unauthorized'});
    }
    if (!session.isCaptureTransferGrantActive(grant)) {
      return _jsonResponse(HttpStatus.forbidden, {
        'error': 'transfer_forbidden',
      });
    }
    final store = captureInboxStore;
    if (store == null) {
      return _jsonResponse(HttpStatus.serviceUnavailable, {
        'error': 'capture_inbox_unavailable',
      });
    }
    final captureId = _captureIdFromPath(request.path);
    if (captureId == null) {
      return _jsonResponse(HttpStatus.badRequest, {'error': 'invalid_path'});
    }

    final contentLengthText = _header(
      request.headers,
      HttpHeaders.contentLengthHeader,
    );
    final contentType = _header(request.headers, HttpHeaders.contentTypeHeader);
    final deviceIdText = _header(request.headers, 'x-capture-device-id');
    final sequenceText = _header(request.headers, 'x-capture-sequence');
    final capturedAtText = _header(request.headers, 'x-captured-at');
    final sha256Text = _header(request.headers, 'x-capture-sha256');
    if (contentLengthText == null ||
        !RegExp(r'^[0-9]+$').hasMatch(contentLengthText) ||
        contentType == null ||
        deviceIdText == null ||
        sequenceText == null ||
        capturedAtText == null ||
        sha256Text == null) {
      return _jsonResponse(HttpStatus.badRequest, {'error': 'invalid_headers'});
    }

    final declaredLength = int.tryParse(contentLengthText);
    if (declaredLength == null || declaredLength <= 0) {
      return _jsonResponse(HttpStatus.badRequest, {'error': 'invalid_length'});
    }
    if (declaredLength > store.limits.maxPhotoBytes) {
      return _jsonResponse(HttpStatus.requestEntityTooLarge, {
        'error': 'photo_too_large',
      });
    }
    if (request.contentLength == null ||
        request.contentLength != declaredLength) {
      return _jsonResponse(HttpStatus.badRequest, {
        'error': 'content_length_mismatch',
      });
    }

    final sequence = int.tryParse(sequenceText);
    final capturedAt = DateTime.tryParse(capturedAtText);
    if (sequence == null || sequence <= 0 || capturedAt == null) {
      return _jsonResponse(HttpStatus.badRequest, {
        'error': 'invalid_metadata',
      });
    }
    late final CaptureMetadata metadata;
    try {
      metadata = CaptureMetadata(
        captureId: captureId,
        deviceId: CaptureDeviceId(deviceIdText),
        sequence: sequence,
        capturedAt: capturedAt,
        byteLength: declaredLength,
        mimeType: contentType,
        sha256: sha256Text,
      );
    } on ArgumentError {
      return _jsonResponse(HttpStatus.badRequest, {
        'error': 'invalid_metadata',
      });
    }
    if (contentType.trim().toLowerCase() != metadata.mimeType) {
      return _jsonResponse(HttpStatus.badRequest, {
        'error': 'invalid_mime_type',
      });
    }
    diagnostics.record('host_metadata_prepare_ms', metadataWatch.elapsed);
    diagnostics.setPhotoProfile(
      CapturePhotoProfile.fromStorageValue(
        _header(request.headers, 'x-capture-profile'),
      ),
    );

    try {
      final outcome = await store.receiveWithOutcome(
        metadata: metadata,
        authenticatedSourceId: grant.sourceId,
        body: request.body,
      );
      if (!session.isCaptureTransferGrantActive(grant)) {
        return _jsonResponse(HttpStatus.unauthorized, {
          'error': 'session_ended',
        });
      }
      return _jsonResponse(
        outcome.created ? HttpStatus.created : HttpStatus.ok,
        {
          'captureId': outcome.receipt.captureId.value,
          'sha256': outcome.receipt.sha256,
          'receivedAt': outcome.receipt.receivedAt.toIso8601String(),
        },
      );
    } on CaptureInboxException catch (error) {
      return _inboxFailureResponse(error);
    } on TimeoutException {
      return _jsonResponse(HttpStatus.requestTimeout, {
        'error': 'upload_timeout',
      });
    } on Exception {
      return _jsonResponse(HttpStatus.internalServerError, {
        'error': 'upload_failed',
      });
    }
  }

  Future<LocalTransportResponse> _pair(LocalTransportRequest request) async {
    final grant = request.authorizationContext;
    if (grant is! PairingTokenGrant) {
      return _jsonResponse(HttpStatus.unauthorized, {'error': 'unauthorized'});
    }
    final body = _decodeJsonObject(request.body);
    if (body == null ||
        body['sessionId'] is! String ||
        body['requestId'] is! String ||
        body['sourceCredential'] is! String) {
      return _jsonResponse(HttpStatus.badRequest, {'error': 'invalid_request'});
    }

    final outcome = await session.requestPairing(
      grant: grant,
      requestSessionId: body['sessionId'] as String,
      requestId: body['requestId'] as String,
      sourceCredential: body['sourceCredential'] as String,
    );
    if (!outcome.succeeded) {
      return _pairingFailureResponse(outcome.failure!);
    }
    return _pairingRequestResponse(
      session.sessionId,
      outcome.request!,
      created: outcome.created,
    );
  }

  Future<LocalTransportResponse> _pairingStatus(
    LocalTransportRequest request,
  ) async {
    final grant = request.authorizationContext;
    if (grant is! PairingStatusGrant) {
      return _jsonResponse(HttpStatus.unauthorized, {'error': 'unauthorized'});
    }
    final body = _decodeJsonObject(request.body);
    if (body == null ||
        body['sessionId'] is! String ||
        body['requestId'] is! String) {
      return _jsonResponse(HttpStatus.badRequest, {'error': 'invalid_request'});
    }

    final outcome = await session.pairingStatus(
      grant: grant,
      requestSessionId: body['sessionId'] as String,
      requestId: body['requestId'] as String,
    );
    if (!outcome.succeeded) {
      return _pairingFailureResponse(outcome.failure!);
    }
    return _pairingRequestResponse(
      session.sessionId,
      outcome.request!,
      created: outcome.created,
    );
  }

  Future<LocalTransportResponse> _heartbeat(
    LocalTransportRequest request,
  ) async {
    final grant = request.authorizationContext;
    if (grant is! SourceCredentialGrant) {
      return _jsonResponse(HttpStatus.unauthorized, {'error': 'unauthorized'});
    }
    final body = _decodeJsonObject(request.body);
    if (body == null ||
        body['sessionId'] is! String ||
        body['sourceId'] is! String) {
      return _jsonResponse(HttpStatus.badRequest, {'error': 'invalid_request'});
    }

    final accepted = await session.recordHeartbeat(
      grant: grant,
      requestSessionId: body['sessionId'] as String,
      sourceId: body['sourceId'] as String,
    );
    if (!accepted) {
      return _jsonResponse(HttpStatus.unauthorized, {'error': 'unauthorized'});
    }
    return _jsonResponse(HttpStatus.ok, {
      'sessionId': session.sessionId,
      'sourceId': body['sourceId'],
      'status': SourceConnectionStatus.connected.name,
    });
  }
}

class CaptureSessionHost {
  CaptureSessionHost._({required this.session, required this.server});

  final CaptureSession session;
  final LocalHttpsServer server;
  bool _closed = false;

  String get bindAddress => server.bindAddress;
  int get port => server.port;
  String get certificateSha256 => server.certificateSha256;
  List<String> get certificateSanIps => server.certificateSanIps;

  static Future<CaptureSessionHost> bind({
    required CaptureSession session,
    required String ipv4Address,
    CaptureInboxStore? captureInboxStore,
  }) async {
    if (!session.isActive) {
      throw StateError('Cannot host a terminated session.');
    }
    final service = CaptureSessionHttpService(
      session,
      captureInboxStore: captureInboxStore,
    );
    final server = await bindLocalHttps(
      ipv4Address: ipv4Address,
      authorizer: service.authorize,
      handler: service.handle,
      streamingHandler: service.handleStreaming,
      maximumStreamingRequestBytes:
          captureInboxStore?.limits.maxPhotoBytes ?? 64 * 1024 * 1024,
    );
    return CaptureSessionHost._(session: session, server: server);
  }

  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    await session.terminate();
    await server.close();
  }
}

bool _isCaptureNamespace(String requestPath) =>
    requestPath == '/v2/captures' ||
    requestPath.startsWith(captureUploadPrefix);

CaptureId? _captureIdFromPath(String requestPath) {
  if (!requestPath.startsWith(captureUploadPrefix)) return null;
  final value = requestPath.substring(captureUploadPrefix.length);
  if (value.isEmpty || value.contains('/') || value.contains('\\')) return null;
  try {
    return CaptureId(value);
  } on ArgumentError {
    return null;
  }
}

String? _header(Map<String, String> headers, String name) {
  for (final entry in headers.entries) {
    if (entry.key.toLowerCase() == name.toLowerCase()) {
      return entry.value.trim();
    }
  }
  return null;
}

LocalTransportResponse _inboxFailureResponse(CaptureInboxException error) {
  final (status, code) = switch (error.failure) {
    CaptureInboxFailure.invalidSource => (
      HttpStatus.badRequest,
      'invalid_metadata',
    ),
    CaptureInboxFailure.photoTooLarge => (
      HttpStatus.requestEntityTooLarge,
      'photo_too_large',
    ),
    CaptureInboxFailure.quotaExceeded => (
      HttpStatus.serviceUnavailable,
      'inbox_unavailable',
    ),
    CaptureInboxFailure.integrityMismatch => (
      HttpStatus.unprocessableEntity,
      'integrity_mismatch',
    ),
    CaptureInboxFailure.captureIdConflict => (
      HttpStatus.conflict,
      'capture_conflict',
    ),
    CaptureInboxFailure.captureNotFound => (
      HttpStatus.notFound,
      'capture_not_found',
    ),
    CaptureInboxFailure.writeFailed => (
      HttpStatus.internalServerError,
      'upload_failed',
    ),
    CaptureInboxFailure.persistedFileUnavailable => (
      HttpStatus.internalServerError,
      'stored_image_unavailable',
    ),
    CaptureInboxFailure.receiveTimedOut => (
      HttpStatus.requestTimeout,
      'upload_timeout',
    ),
  };
  return _jsonResponse(status, {'error': code});
}

String? _parseBearer(String? authorizationHeader) {
  if (authorizationHeader == null ||
      authorizationHeader.length < 8 ||
      authorizationHeader.substring(0, 7).toLowerCase() != 'bearer ') {
    return null;
  }
  final token = authorizationHeader.substring(7).trim();
  return token.isEmpty ? null : token;
}

Map<String, dynamic>? _decodeJsonObject(List<int> bytes) {
  try {
    final decoded = jsonDecode(utf8.decode(bytes));
    return decoded is Map<String, dynamic> ? decoded : null;
  } on FormatException {
    return null;
  }
}

LocalTransportResponse _pairingFailureResponse(PairingFailure failure) {
  final (status, error) = switch (failure) {
    PairingFailure.sessionTerminated => (HttpStatus.gone, 'session_ended'),
    PairingFailure.invalidPairingToken => (
      HttpStatus.unauthorized,
      'invalid_pairing_token',
    ),
    PairingFailure.pairingTokenExpired => (
      HttpStatus.unauthorized,
      'pairing_token_expired',
    ),
    PairingFailure.wrongSession => (HttpStatus.conflict, 'wrong_session'),
    PairingFailure.invalidRequest => (HttpStatus.badRequest, 'invalid_request'),
    PairingFailure.pairingAlreadyUsed => (
      HttpStatus.conflict,
      'pairing_already_used',
    ),
    PairingFailure.sourceCredentialAlreadyAssociated => (
      HttpStatus.conflict,
      'source_credential_already_associated',
    ),
    PairingFailure.pairingRequestNotFound => (
      HttpStatus.notFound,
      'pairing_request_not_found',
    ),
    PairingFailure.pairingRequestExpired => (
      HttpStatus.gone,
      'pairing_request_expired',
    ),
    PairingFailure.pairingRequestAlreadyDecided => (
      HttpStatus.conflict,
      'pairing_request_already_decided',
    ),
  };
  return _jsonResponse(status, {'error': error});
}

LocalTransportResponse _pairingRequestResponse(
  String sessionId,
  PairingRequestSnapshot request, {
  required bool created,
}) {
  final (statusCode, status) = switch (request.status) {
    PairingRequestStatus.pending => (HttpStatus.accepted, 'pending'),
    PairingRequestStatus.approved => (HttpStatus.ok, 'approved'),
    PairingRequestStatus.rejected => (HttpStatus.forbidden, 'rejected'),
    PairingRequestStatus.expired => (HttpStatus.gone, 'expired'),
  };
  final body = <String, Object>{
    'sessionId': sessionId,
    'requestId': request.requestId,
    'status': status,
    'created': created,
  };
  final sourceId = request.sourceId;
  if (sourceId != null) body['sourceId'] = sourceId;
  return _jsonResponse(statusCode, body);
}

LocalTransportResponse _jsonResponse(int statusCode, Object body) {
  return LocalTransportResponse(
    statusCode: statusCode,
    headers: const {'content-type': 'application/json; charset=utf-8'},
    body: utf8.encode(jsonEncode(body)),
  );
}
