import 'package:flutter_test/flutter_test.dart';

import '../tool/tls_spike.dart';

void main() {
  test(
    'OpenSSL generates a certificate and HttpClient pins it exactly',
    () async {
      final report = await runTlsSpike();

      expect(report.opensslVersion, startsWith('OpenSSL 3.5.'));
      expect(report.fingerprint, matches(RegExp(r'^[0-9a-f]{64}$')));
      expect(report.expectedCertificateAccepted, isTrue);
      expect(report.expectedPinCallbackInvoked, isTrue);
      expect(report.wrongFingerprintRejected, isTrue);
      expect(report.wrongPinCallbackInvoked, isTrue);
    },
  );
}
