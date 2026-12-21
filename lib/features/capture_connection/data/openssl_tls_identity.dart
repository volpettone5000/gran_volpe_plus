import 'dart:ffi' as ffi;
import 'dart:io';
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:openssl3/evp.dart' as evp;
import 'package:openssl3/openssl3.dart' as openssl;

class OpenSslTlsIdentity {
  OpenSslTlsIdentity({
    required this.certificatePem,
    required this.privateKeyPem,
    required this.certificateDer,
    required this.fingerprintSha256,
    required this.subjectAltNameText,
  });

  final Uint8List certificatePem;
  final Uint8List privateKeyPem;
  final Uint8List certificateDer;
  final String fingerprintSha256;
  final String subjectAltNameText;

  void clearPrivateKey() {
    privateKeyPem.fillRange(0, privateKeyPem.length, 0);
  }
}

OpenSslTlsIdentity generateOpenSslTlsIdentity(InternetAddress address) {
  if (address.type != InternetAddressType.IPv4 ||
      address.address == InternetAddress.anyIPv4.address) {
    throw ArgumentError.value(
      address.address,
      'address',
      'A specific IPv4 address is required.',
    );
  }

  openssl.initNoConfig();
  final keyContext = ffi.Pointer<openssl.EVP_PKEY_CTX>.fromAddress(0);
  var activeKeyContext = keyContext;
  var privateKey = ffi.Pointer<openssl.EVP_PKEY>.fromAddress(0);
  var certificate = ffi.Pointer<openssl.X509>.fromAddress(0);
  var subject = ffi.Pointer<openssl.X509_NAME>.fromAddress(0);

  try {
    return using((arena) {
      final algorithm = 'RSA'.toNativeUtf8(allocator: arena);
      activeKeyContext = openssl.EVP_PKEY_CTX_new_from_name(
        ffi.nullptr,
        algorithm.cast(),
        ffi.nullptr,
      );
      _checkPointer(activeKeyContext, 'EVP_PKEY_CTX_new_from_name');
      _checkOne(
        openssl.EVP_PKEY_keygen_init(activeKeyContext),
        'EVP_PKEY_keygen_init',
      );
      _checkOne(
        openssl.EVP_PKEY_CTX_set_rsa_keygen_bits(activeKeyContext, 2048),
        'EVP_PKEY_CTX_set_rsa_keygen_bits',
      );

      final generatedKey = arena<ffi.Pointer<openssl.EVP_PKEY>>();
      _checkOne(
        openssl.EVP_PKEY_keygen(activeKeyContext, generatedKey),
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
        openssl.X509_gmtime_adj(openssl.X509_getm_notAfter(certificate), 86400),
        'X509_gmtime_adj(notAfter)',
      );

      subject = openssl.X509_NAME_new();
      _checkPointer(subject, 'X509_NAME_new');
      final commonName = address.address.toNativeUtf8(allocator: arena);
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

      _addExtension(
        arena,
        certificate,
        'subjectAltName',
        'IP:${address.address}',
      );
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
      final sanText = _readSubjectAltName(arena, certificate);
      if (!sanText.contains('IP Address:${address.address}')) {
        throw StateError(
          'Generated certificate SAN does not match the selected IPv4 address.',
        );
      }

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
        final encodedLength = openssl.i2d_X509(certificate, derCursor);
        if (encodedLength != derLength) {
          throw openssl.OpenSSLException.drain('i2d_X509');
        }
        final certificateDer = Uint8List.fromList(
          derBuffer.cast<ffi.Uint8>().asTypedList(derLength),
        );

        return OpenSslTlsIdentity(
          certificatePem: _readBio(arena, certificateBio),
          privateKeyPem: _readBio(arena, keyBio),
          certificateDer: certificateDer,
          fingerprintSha256: _toHex(evp.Digest.sha256.hash(certificateDer)),
          subjectAltNameText: sanText,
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
    if (activeKeyContext.address != 0) {
      openssl.EVP_PKEY_CTX_free(activeKeyContext);
    }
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

String _readSubjectAltName(Arena arena, ffi.Pointer<openssl.X509> certificate) {
  final extensionIndex = openssl.X509_get_ext_by_NID(
    certificate,
    openssl.NID_subject_alt_name,
    -1,
  );
  if (extensionIndex < 0) {
    throw StateError('Generated certificate has no subjectAltName extension.');
  }
  final extension = openssl.X509_get_ext(certificate, extensionIndex);
  _checkPointer(extension, 'X509_get_ext(subjectAltName)');
  final bio = openssl.BIO_new(openssl.BIO_s_mem());
  _checkPointer(bio, 'BIO_new(subjectAltName)');
  try {
    _checkOne(
      openssl.X509V3_EXT_print(bio, extension, 0, 0),
      'X509V3_EXT_print(subjectAltName)',
    );
    return String.fromCharCodes(_readBio(arena, bio));
  } finally {
    openssl.BIO_free(bio);
  }
}

Uint8List _readBio(Arena arena, ffi.Pointer<openssl.BIO> bio) {
  final length = openssl.BIO_ctrl_pending(bio);
  if (length <= 0) {
    throw StateError('OpenSSL BIO did not contain output.');
  }
  final output = arena<ffi.UnsignedChar>(length);
  final read = openssl.BIO_read(bio, output.cast(), length);
  if (read != length) {
    throw StateError('OpenSSL BIO returned $read bytes; expected $length.');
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

String _toHex(List<int> bytes) =>
    bytes.map((byte) => byte.toRadixString(16).padLeft(2, '0')).join();
