import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';

void main() {
  test('the Web implementation does not expose a native HTTPS client', () {
    if (!kIsWeb) return;

    expect(
      () => connectLocalHttps(
        ipv4Address: '127.0.0.1',
        port: 443,
        certificateSha256: '0' * 64,
      ),
      throwsUnsupportedError,
    );
  });
}
