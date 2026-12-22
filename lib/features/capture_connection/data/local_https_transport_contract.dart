import 'dart:typed_data';

const localHttpsRequestTimeout = Duration(seconds: 8);
const localHttpsHeartbeatTimeout = Duration(seconds: 4);

typedef LocalRequestAuthorizer = Future<LocalRequestAuthorization> Function(
  LocalTransportRequestContext request,
);
typedef LocalRequestHandler = Future<LocalTransportResponse> Function(
  LocalTransportRequest request,
);

class LocalTransportRequestContext {
  const LocalTransportRequestContext({
    required this.method,
    required this.path,
    required this.authorizationHeader,
  });

  final String method;
  final String path;
  final String? authorizationHeader;
}

class LocalRequestAuthorization {
  const LocalRequestAuthorization.allow([this.context]) : allowed = true;
  const LocalRequestAuthorization.deny() : allowed = false, context = null;

  final bool allowed;
  final Object? context;
}

class LocalTransportRequest {
  LocalTransportRequest({
    required this.method,
    required this.path,
    required Map<String, String> headers,
    required List<int> body,
    required this.authorizationContext,
  }) : headers = Map.unmodifiable(headers),
       body = Uint8List.fromList(body);

  final String method;
  final String path;
  final Map<String, String> headers;
  final Uint8List body;
  final Object? authorizationContext;
}

class LocalTransportResponse {
  LocalTransportResponse({
    required this.statusCode,
    required Map<String, String> headers,
    required List<int> body,
  }) : headers = Map.unmodifiable(headers),
       body = Uint8List.fromList(body);

  final int statusCode;
  final Map<String, String> headers;
  final Uint8List body;
}

class LocalHttpsTransportException implements Exception {
  const LocalHttpsTransportException(this.message, this.cause);

  final String message;
  final Object cause;

  @override
  String toString() => '$message (${cause.runtimeType})';
}

abstract interface class LocalHttpsServer {
  String get bindAddress;
  int get port;
  String get certificateSha256;
  List<String> get certificateSanIps;

  Future<void> close();
}

abstract interface class LocalHttpsClient {
  Future<LocalTransportResponse> send({
    required String method,
    required String path,
    Map<String, String> headers,
    List<int> body,
    Duration? timeout,
  });

  void close();
}
