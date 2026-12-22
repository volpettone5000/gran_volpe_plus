import 'dart:convert';

class PairingQrPayload {
  const PairingQrPayload({
    required this.host,
    required this.port,
    required this.sessionId,
    required this.pairingToken,
    required this.certificateSha256,
  });

  static const type = 'gran-volpe-pair';
  static const version = 2;

  final String host;
  final int port;
  final String sessionId;
  final String pairingToken;
  final String certificateSha256;

  String encode() {
    _validate();
    return jsonEncode({
      'type': type,
      'v': version,
      'host': host,
      'port': port,
      'sessionId': sessionId,
      'pairingToken': pairingToken,
      'certificateSha256': certificateSha256,
    });
  }

  factory PairingQrPayload.decode(String value) {
    if (value.length > 2048) {
      throw const FormatException('Pairing QR payload is too large.');
    }
    final decoded = jsonDecode(value);
    if (decoded is! Map<String, dynamic> ||
        decoded['type'] != type ||
        decoded['v'] != version ||
        decoded['host'] is! String ||
        decoded['port'] is! int ||
        decoded['sessionId'] is! String ||
        decoded['pairingToken'] is! String ||
        decoded['certificateSha256'] is! String) {
      throw const FormatException('Unsupported pairing QR payload.');
    }

    final payload = PairingQrPayload(
      host: decoded['host'] as String,
      port: decoded['port'] as int,
      sessionId: decoded['sessionId'] as String,
      pairingToken: decoded['pairingToken'] as String,
      certificateSha256: decoded['certificateSha256'] as String,
    );
    try {
      payload._validate();
    } on ArgumentError catch (error) {
      throw FormatException(error.message.toString());
    }
    return payload;
  }

  void _validate() {
    if (!_isIpv4(host)) {
      throw ArgumentError.value(
        host,
        'host',
        'A valid IPv4 address is required.',
      );
    }
    if (port < 1 || port > 65535) {
      throw RangeError.range(port, 1, 65535, 'port');
    }
    if (!_isCanonicalToken(sessionId, 16)) {
      throw ArgumentError.value(sessionId, 'sessionId', 'Invalid session ID.');
    }
    if (!_isCanonicalToken(pairingToken, 32)) {
      throw ArgumentError.value(
        pairingToken,
        'pairingToken',
        'Invalid pairing token.',
      );
    }
    if (!RegExp(r'^[0-9a-f]{64}$').hasMatch(certificateSha256)) {
      throw ArgumentError.value(
        certificateSha256,
        'certificateSha256',
        'Expected a lowercase SHA-256 fingerprint.',
      );
    }
  }
}

bool _isIpv4(String value) {
  final octets = value.split('.');
  if (octets.length != 4) return false;
  final values = <int>[];
  for (final octet in octets) {
    final value = int.tryParse(octet);
    if (value == null ||
        value < 0 ||
        value > 255 ||
        value.toString() != octet) {
      return false;
    }
    values.add(value);
  }
  if (values.every((octet) => octet == 0) ||
      values[0] == 127 ||
      values[0] >= 224) {
    return false;
  }
  return true;
}

bool _isCanonicalToken(String value, int expectedBytes) {
  if (!RegExp(r'^[A-Za-z0-9_-]+$').hasMatch(value)) return false;
  try {
    final padding = '=' * ((4 - value.length % 4) % 4);
    final bytes = base64Url.decode('$value$padding');
    return bytes.length == expectedBytes &&
        base64Url.encode(bytes).replaceAll('=', '') == value;
  } on FormatException {
    return false;
  }
}
