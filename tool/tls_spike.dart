import 'dart:async';
import 'dart:ffi' as ffi;
import 'dart:io';
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:openssl3/evp.dart' as evp;
import 'package:openssl3/openssl3.dart' as openssl;

class TlsSpikeReport {
  const TlsSpikeReport({
    required this.opensslVersion,
    required this.fingerprint,
    required this.expectedCertificateAccepted,
    required this.wrongFingerprintRejected,
    required this.expectedPinCallbackInvoked,
    required this.wrongPinCallbackInvoked,
  });

  final String opensslVersion;
  final String fingerprint;
  final bool expectedCertificateAccepted;
  final bool wrongFingerprintRejected;
  final bool expectedPinCallbackInvoked;
  final bool wrongPinCallbackInvoked;
}

class _TemporaryCertificate {
  const _TemporaryCertificate({
    required this.certificatePem,
    required this.privateKeyPem,
    required this.der,
  });

  final Uint8List certificatePem;
  final Uint8List privateKeyPem;
  final Uint8List der;
}

class _RequestResult {
  const _RequestResult({
    required this.accepted,
    required this.pinCallbackInvoked,
  });

  final bool accepted;
  final bool pinCallbackInvoked;
}

Future<TlsSpikeReport> runTlsSpike() async {
  openssl.initNoConfig();
  final certificate = _generateCertificate('127.0.0.1');
  final fingerprint = evp.Digest.sha256.hash(certificate.der);
  final fingerprintHex = _toHex(fingerprint);

  final serverContext = SecurityContext(withTrustedRoots: false)
    ..useCertificateChainBytes(certificate.certificatePem)
    ..usePrivateKeyBytes(certificate.privateKeyPem);
  final server = await HttpServer.bindSecure(
    InternetAddress.loopbackIPv4,
    0,
    serverContext,
  );
  final requests = server.listen((request) {
    request.response
      ..statusCode = HttpStatus.ok
      ..write('tls-spike-ok');
    unawaited(request.response.close());
  });

  try {
    final accepted = await _requestWithPin(server, '127.0.0.1', fingerprint);
    final wrongFingerprint = Uint8List.fromList(fingerprint);
    wrongFingerprint[0] ^= 0x01;
    final rejected = await _requestWithPin(
      server,
      '127.0.0.1',
      wrongFingerprint,
    );

    return TlsSpikeReport(
      opensslVersion: openssl.OpenSSLCapabilities.instance.versionString,
      fingerprint: fingerprintHex,
      expectedCertificateAccepted: accepted.accepted,
      wrongFingerprintRejected: !rejected.accepted,
      expectedPinCallbackInvoked: accepted.pinCallbackInvoked,
      wrongPinCallbackInvoked: rejected.pinCallbackInvoked,
    );
  } finally {
    await requests.cancel();
    await server.close(force: true);
  }
}

Future<_RequestResult> _requestWithPin(
  HttpServer server,
  String host,
  Uint8List expectedFingerprint,
) async {
  var callbackInvoked = false;
  final client = HttpClient(context: SecurityContext(withTrustedRoots: false));
  client.badCertificateCallback = (certificate, actualHost, actualPort) {
    callbackInvoked = true;
    if (actualHost != host || actualPort != server.port) {
      return false;
    }

    return _constantTimeEquals(
      evp.Digest.sha256.hash(certificate.der),
      expectedFingerprint,
    );
  };

  try {
    final request = await client.getUrl(
      Uri(scheme: 'https', host: host, port: server.port, path: '/probe'),
    );
    final response = await request.close();
    await response.drain<void>();
    return _RequestResult(
      accepted: response.statusCode == HttpStatus.ok,
      pinCallbackInvoked: callbackInvoked,
    );
  } on HandshakeException {
    return _RequestResult(accepted: false, pinCallbackInvoked: callbackInvoked);
  } on SocketException {
    return _RequestResult(accepted: false, pinCallbackInvoked: callbackInvoked);
  } finally {
    client.close(force: true);
  }
}

_TemporaryCertificate _generateCertificate(String host) {
  final privateKeyContext = ffi.Pointer<openssl.EVP_PKEY_CTX>.fromAddress(0);
  var keyContext = privateKeyContext;
  var privateKey = ffi.Pointer<openssl.EVP_PKEY>.fromAddress(0);
  var certificate = ffi.Pointer<openssl.X509>.fromAddress(0);
  var subject = ffi.Pointer<openssl.X509_NAME>.fromAddress(0);

  try {
    return using((arena) {
      final algorithm = 'RSA'.toNativeUtf8(allocator: arena);
      keyContext = openssl.EVP_PKEY_CTX_new_from_name(
        ffi.nullptr,
        algorithm.cast(),
        ffi.nullptr,
      );
      _checkPointer(keyContext, 'EVP_PKEY_CTX_new_from_name');
      _checkOne(
        openssl.EVP_PKEY_keygen_init(keyContext),
        'EVP_PKEY_keygen_init',
      );
      _checkOne(
        openssl.EVP_PKEY_CTX_set_rsa_keygen_bits(keyContext, 2048),
        'EVP_PKEY_CTX_set_rsa_keygen_bits',
      );

      final generatedKey = arena<ffi.Pointer<openssl.EVP_PKEY>>();
      _checkOne(
        openssl.EVP_PKEY_keygen(keyContext, generatedKey),
        'EVP_PKEY_keygen',
      );
      privateKey = generatedKey.value;

      certificate = openssl.X509_new();
      _checkPointer(certificate, 'X509_new');
      _checkOne(openssl.X509_set_version(certificate, 2), 'X509_set_version');

      final serial = evp.Random.privateBytes(6)
          .fold<int>(0, (value, byte) => (value << 8) | byte);
      _checkOne(
        openssl.ASN1_INTEGER_set_uint64(
          openssl.X509_get_serialNumber(certificate),
          serial == 0 ? 1 : serial,
        ),
        'ASN1_INTEGER_set_uint64',
      );
      _checkPointer(
        openssl.X509_gmtime_adj(openssl.X509_getm_notBefore(certificate), -60),
        'X509_gmtime_adj(notBefore)',
      );
      _checkPointer(
        openssl.X509_gmtime_adj(openssl.X509_getm_notAfter(certificate), 3600),
        'X509_gmtime_adj(notAfter)',
      );

      subject = openssl.X509_NAME_new();
      _checkPointer(subject, 'X509_NAME_new');
      final commonName = 'localhost'.toNativeUtf8(allocator: arena);
      _checkOne(
        openssl.X509_NAME_add_entry_by_txt(
          subject,
          'CN'.toNativeUtf8(allocator: arena).cast(),
          openssl.MBSTRING_ASC,
          commonName.cast(),
          -1,
          -1,
          0,
        ),
        'X509_NAME_add_entry_by_txt',
      );
      _checkOne(
        openssl.X509_set_subject_name(certificate, subject),
        'X509_set_subject_name',
      );
      _checkOne(
        openssl.X509_set_issuer_name(certificate, subject),
        'X509_set_issuer_name',
      );
      _checkOne(
        openssl.X509_set_pubkey(certificate, privateKey),
        'X509_set_pubkey',
      );

      _addExtension(arena, certificate, 'subjectAltName', 'IP:$host');
      _addExtension(
        arena,
        certificate,
        'basicConstraints',
        'critical,CA:FALSE',
      );
      _addExtension(
        arena,
        certificate,
        'keyUsage',
        'critical,digitalSignature,keyEncipherment',
      );
      _addExtension(arena, certificate, 'extendedKeyUsage', 'serverAuth');

      _checkPositive(
        openssl.X509_sign(certificate, privateKey, openssl.EVP_sha256()),
        'X509_sign',
      );

      final certificateBio = openssl.BIO_new(openssl.BIO_s_mem());
      _checkPointer(certificateBio, 'BIO_new(certificate)');
      var keyBio = ffi.Pointer<openssl.BIO>.fromAddress(0);
      try {
        keyBio = openssl.BIO_new(openssl.BIO_s_mem());
        _checkPointer(keyBio, 'BIO_new(private key)');
        _checkOne(
          openssl.PEM_write_bio_X509(certificateBio, certificate),
          'PEM_write_bio_X509',
        );
        _checkOne(
          openssl.PEM_write_bio_PrivateKey(
            keyBio,
            privateKey,
            ffi.nullptr,
            ffi.nullptr,
            0,
            ffi.nullptr,
            ffi.nullptr,
          ),
          'PEM_write_bio_PrivateKey',
        );
        final derLength = openssl.i2d_X509(certificate, ffi.nullptr);
        if (derLength <= 0) {
          throw openssl.OpenSSLException.drain('i2d_X509(length)');
        }
        final derBuffer = arena<ffi.UnsignedChar>(derLength);
        final derCursor = arena<ffi.Pointer<ffi.UnsignedChar>>();
        derCursor.value = derBuffer;
        _checkPositive(openssl.i2d_X509(certificate, derCursor), 'i2d_X509');

        return _TemporaryCertificate(
          certificatePem: _readBio(arena, certificateBio),
          privateKeyPem: _readBio(arena, keyBio),
          der: Uint8List.fromList(
            derBuffer.cast<ffi.Uint8>().asTypedList(derLength),
          ),
        );
      } finally {
        if (keyBio.address != 0) openssl.BIO_free(keyBio);
        openssl.BIO_free(certificateBio);
      }
    });
  } finally {
    if (certificate.address != 0) openssl.X509_free(certificate);
    if (subject.address != 0) openssl.X509_NAME_free(subject);
    if (privateKey.address != 0) openssl.EVP_PKEY_free(privateKey);
    if (keyContext.address != 0) openssl.EVP_PKEY_CTX_free(keyContext);
  }
}

void _addExtension(
  Arena arena,
  ffi.Pointer<openssl.X509> certificate,
  String name,
  String value,
) {
  final objectName = name.toNativeUtf8(allocator: arena);
  final extensionName = openssl.OBJ_txt2nid(objectName.cast());
  if (extensionName == 0) {
    throw openssl.OpenSSLException.drain('OBJ_txt2nid($name)');
  }
  final extensionValue = value.toNativeUtf8(allocator: arena);
  final extension = openssl.X509V3_EXT_conf_nid(
    ffi.nullptr,
    ffi.nullptr,
    extensionName,
    extensionValue.cast(),
  );
  _checkPointer(extension, 'X509V3_EXT_conf_nid($name)');
  try {
    _checkOne(
      openssl.X509_add_ext(certificate, extension, -1),
      'X509_add_ext($name)',
    );
  } finally {
    openssl.X509_EXTENSION_free(extension);
  }
}

Uint8List _readBio(Arena arena, ffi.Pointer<openssl.BIO> bio) {
  final length = openssl.BIO_ctrl_pending(bio);
  if (length <= 0) {
    throw StateError('OpenSSL BIO did not contain output');
  }
  final output = arena<ffi.UnsignedChar>(length);
  final read = openssl.BIO_read(bio, output.cast(), length);
  if (read != length) {
    throw StateError('OpenSSL BIO returned $read bytes; expected $length');
  }
  return Uint8List.fromList(output.cast<ffi.Uint8>().asTypedList(read));
}

void _checkOne(int result, String operation) {
  if (result != 1) {
    throw openssl.OpenSSLException.drain(operation);
  }
}

void _checkPositive(int result, String operation) {
  if (result <= 0) {
    throw openssl.OpenSSLException.drain(operation);
  }
}

void _checkPointer<T extends ffi.NativeType>(
  ffi.Pointer<T> pointer,
  String operation,
) {
  if (pointer.address == 0) {
    throw openssl.OpenSSLException.drain(operation);
  }
}

bool _constantTimeEquals(List<int> left, List<int> right) {
  if (left.length != right.length) return false;
  var difference = 0;
  for (var index = 0; index < left.length; index++) {
    difference |= left[index] ^ right[index];
  }
  return difference == 0;
}

String _toHex(List<int> bytes) =>
    bytes.map((byte) => byte.toRadixString(16).padLeft(2, '0')).join();
