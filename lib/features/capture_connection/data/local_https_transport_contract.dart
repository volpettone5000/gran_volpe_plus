import 'dart:typed_data';

typedef LocalRequestAuthorizer = Future<bool> Function(
  String? authorizationHeader,
);
typedef LocalRequestHandler = Future<LocalTransportResponse> Function(
  LocalTransportRequest request,
);

class LocalTransportRequest {
  LocalTransportRequest({
    required this.method,
    required this.path,
    required Map<String, String> headers,
    required List<int> body,
  }) : headers = Map.unmodifiable(headers),
       body = Uint8List.fromList(body);

  final String method;
  final String path;
  final Map<String, String> headers;
  final Uint8List body;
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
  });

  void close();
}
