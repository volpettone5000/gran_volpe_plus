import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/pairing_qr_payload.dart';

void main() {
  test('round trips a versioned QR invite without changing secrets', () {
    final tokens = _TokenGenerator();
    final payload = PairingQrPayload(
      host: '192.168.1.25',
      port: 43210,
      sessionId: tokens.generate(16),
      pairingToken: tokens.generate(32),
      certificateSha256: 'a' * 64,
    );

    final decoded = PairingQrPayload.decode(payload.encode());

    expect(decoded.host, payload.host);
    expect(decoded.port, payload.port);
    expect(decoded.sessionId, payload.sessionId);
    expect(decoded.pairingToken, payload.pairingToken);
    expect(decoded.certificateSha256, payload.certificateSha256);
  });

  test(
    'rejects unknown versions, non-IPv4 hosts and malformed fingerprints',
    () {
      final tokens = _TokenGenerator();
      final valid = <String, Object>{
        'type': PairingQrPayload.type,
        'v': PairingQrPayload.version,
        'host': '192.168.1.25',
        'port': 43210,
        'sessionId': tokens.generate(16),
        'pairingToken': tokens.generate(32),
        'certificateSha256': 'a' * 64,
      };

      expect(
        () => PairingQrPayload.decode(jsonEncode({...valid, 'v': 1})),
        throwsFormatException,
      );
      expect(
        () => PairingQrPayload.decode(
          jsonEncode({...valid, 'host': '127.0.0.1'}),
        ),
        throwsFormatException,
      );
      expect(
        () => PairingQrPayload.decode(
          jsonEncode({...valid, 'certificateSha256': 'A' * 64}),
        ),
        throwsFormatException,
      );
    },
  );

  test('rejects oversized payloads and noncanonical pairing tokens', () {
    expect(() => PairingQrPayload.decode('x' * 2049), throwsFormatException);
    final tokens = _TokenGenerator();
    final payload = PairingQrPayload(
      host: '192.168.1.25',
      port: 43210,
      sessionId: tokens.generate(16),
      pairingToken: 'z' * 43,
      certificateSha256: 'a' * 64,
    );

    expect(() => payload.encode(), throwsArgumentError);
  });
}

class _TokenGenerator {
  int _counter = 0;

  String generate(int byteLength) {
    final seed = _counter++;
    return base64Url
        .encode(List<int>.generate(byteLength, (index) => (seed + index) % 256))
        .replaceAll('=', '');
  }
}
