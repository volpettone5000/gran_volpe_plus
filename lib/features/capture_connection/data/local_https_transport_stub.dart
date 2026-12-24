import 'local_https_transport_contract.dart';

Future<LocalHttpsServer> bindLocalHttps({
  required String ipv4Address,
  required LocalRequestAuthorizer authorizer,
  required LocalRequestHandler handler,
  LocalStreamingRequestHandler? streamingHandler,
  int maximumStreamingRequestBytes = 64 * 1024 * 1024,
  int maximumConcurrentStreamingRequests = 2,
  Duration streamingIdleTimeout = localHttpsUploadIdleTimeout,
}) {
  throw UnsupportedError('Local HTTPS transport is unavailable on Web.');
}

LocalHttpsClient connectLocalHttps({
  required String ipv4Address,
  required int port,
  required String certificateSha256,
}) {
  throw UnsupportedError('Local HTTPS transport is unavailable on Web.');
}
