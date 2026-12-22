import 'dart:convert';
import 'dart:io';

import '../data/local_https_transport.dart';
import '../domain/capture_session.dart';
import 'capture_session_routes.dart';

class CaptureSessionHttpService {
  const CaptureSessionHttpService(this.session);

  final CaptureSession session;

  Future<LocalRequestAuthorization> authorize(
    LocalTransportRequestContext request,
  ) async {
    if (request.method != 'POST') {
      return const LocalRequestAuthorization.deny();
    }
    final bearer = _parseBearer(request.authorizationHeader);
    if (bearer == null) return const LocalRequestAuthorization.deny();

    if (request.path == pairingPath) {
      final grant = session.authorizePairingToken(bearer);
      return grant == null
          ? const LocalRequestAuthorization.deny()
          : LocalRequestAuthorization.allow(grant);
    }
    if (request.path == pairingStatusPath) {
      final grant = session.authorizePairingStatus(bearer);
      return grant == null
          ? const LocalRequestAuthorization.deny()
          : LocalRequestAuthorization.allow(grant);
    }
    if (request.path == heartbeatPath) {
      final grant = session.authorizeSourceCredential(bearer);
      return grant == null
          ? const LocalRequestAuthorization.deny()
          : LocalRequestAuthorization.allow(grant);
    }
    return const LocalRequestAuthorization.deny();
  }

  Future<LocalTransportResponse> handle(LocalTransportRequest request) async {
    if (request.method != 'POST') {
      return _jsonResponse(HttpStatus.methodNotAllowed, {'error': 'method'});
    }
    if (request.path == pairingPath) return _pair(request);
    if (request.path == pairingStatusPath) return _pairingStatus(request);
    if (request.path == heartbeatPath) return _heartbeat(request);
    return _jsonResponse(HttpStatus.notFound, {'error': 'not_found'});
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
  }) async {
    if (!session.isActive) {
      throw StateError('Cannot host a terminated session.');
    }
    final service = CaptureSessionHttpService(session);
    final server = await bindLocalHttps(
      ipv4Address: ipv4Address,
      authorizer: service.authorize,
      handler: service.handle,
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
