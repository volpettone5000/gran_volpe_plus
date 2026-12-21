import 'local_https_transport_contract.dart';

Future<LocalHttpsServer> bindLocalHttps({
  required String ipv4Address,
  required LocalRequestAuthorizer authorizer,
  required LocalRequestHandler handler,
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
