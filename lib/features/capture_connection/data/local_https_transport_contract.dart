import 'dart:typed_data';

const localHttpsRequestTimeout = Duration(seconds: 8);
const localHttpsHeartbeatTimeout = Duration(seconds: 4);
const localHttpsUploadIdleTimeout = Duration(seconds: 30);
const localHttpsUploadTimeout = Duration(minutes: 2);

typedef LocalRequestAuthorizer = Future<LocalRequestAuthorization> Function(
  LocalTransportRequestContext request,
);
typedef LocalRequestHandler = Future<LocalTransportResponse> Function(
  LocalTransportRequest request,
);
typedef LocalStreamingRequestHandler = Future<LocalTransportResponse> Function(
  LocalTransportStreamRequest request,
);

class LocalTransportRequestContext {
  const LocalTransportRequestContext({
    required this.method,
    required this.path,
    required this.authorizationHeader,
    this.headers = const {},
    this.contentLength,
  });

  final String method;
  final String path;
  final String? authorizationHeader;
  final Map<String, String> headers;
  final int? contentLength;
}

class LocalRequestAuthorization {
  const LocalRequestAuthorization.allow({
    this.context,
    this.streamBody = false,
    this.statusCode = 401,
  }) : allowed = true;
  const LocalRequestAuthorization.deny({this.statusCode = 401})
    : allowed = false,
      context = null,
      streamBody = false;

  final bool allowed;
  final Object? context;
  final bool streamBody;
  final int statusCode;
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

class LocalTransportStreamRequest {
  LocalTransportStreamRequest({
    required this.method,
    required this.path,
    required Map<String, String> headers,
    required this.contentLength,
    required this.body,
    required this.authorizationContext,
  }) : headers = Map.unmodifiable(headers);

  final String method;
  final String path;
  final Map<String, String> headers;
  final int? contentLength;
  final Stream<List<int>> body;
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

  Future<LocalTransportResponse> sendStream({
    required String method,
    required String path,
    required Map<String, String> headers,
    required int contentLength,
    required Stream<List<int>> body,
    Duration? timeout,
    Future<void>? cancellation,
  });

  void close();
}

class LocalHttpsRequestCancelled implements Exception {
  const LocalHttpsRequestCancelled();
}
