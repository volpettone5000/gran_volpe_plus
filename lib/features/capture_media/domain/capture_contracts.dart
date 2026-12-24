import 'dart:async';
import 'dart:typed_data';

enum CapturePhotoProfile {
  economy('economy', 'Economica'),
  standard('standard', 'Standard'),
  highQuality('high_quality', 'Alta qualità');

  const CapturePhotoProfile(this.storageValue, this.label);

  final String storageValue;
  final String label;

  static CapturePhotoProfile fromStorageValue(String? value) =>
      CapturePhotoProfile.values.firstWhere(
        (profile) => profile.storageValue == value,
        orElse: () => CapturePhotoProfile.standard,
      );
}

abstract interface class CapturePhotoProfileStore {
  Future<CapturePhotoProfile> readPhotoProfile();

  Future<void> writePhotoProfile(CapturePhotoProfile profile);
}

final _opaqueIdentifierPattern = RegExp(r'^[A-Za-z0-9._~-]{1,128}$');
final _sha256Pattern = RegExp(r'^[0-9a-fA-F]{64}$');
final _mediaTypePattern = RegExp(
  r'^image/[a-zA-Z0-9.+-]+$',
  caseSensitive: false,
);

String _validateIdentifier(String value, String name) {
  if (!_opaqueIdentifierPattern.hasMatch(value)) {
    throw ArgumentError.value(value, name, 'Expected an opaque identifier.');
  }
  return value;
}

String _validateNonEmpty(String value, String name) {
  if (value.trim().isEmpty) {
    throw ArgumentError.value(value, name, 'Must not be empty.');
  }
  return value;
}

String _validateSha256(String value) {
  if (!_sha256Pattern.hasMatch(value)) {
    throw ArgumentError.value(value, 'sha256', 'Expected a SHA-256 digest.');
  }
  return value.toLowerCase();
}

String _validateMediaType(String value) {
  if (!_mediaTypePattern.hasMatch(value)) {
    throw ArgumentError.value(
      value,
      'mimeType',
      'Expected an image MIME type.',
    );
  }
  return value.toLowerCase();
}

final class CaptureDeviceId {
  CaptureDeviceId(String value) : value = _validateIdentifier(value, 'value');

  final String value;

  @override
  bool operator ==(Object other) =>
      other is CaptureDeviceId && other.value == value;

  @override
  int get hashCode => Object.hash(CaptureDeviceId, value);
}

final class CaptureId {
  CaptureId(String value) : value = _validateIdentifier(value, 'value');

  final String value;

  @override
  bool operator ==(Object other) => other is CaptureId && other.value == value;

  @override
  int get hashCode => Object.hash(CaptureId, value);
}

class CaptureSessionBinding {
  CaptureSessionBinding({required String sessionId, required String sourceId})
    : sessionId = _validateNonEmpty(sessionId, 'sessionId'),
      sourceId = _validateNonEmpty(sourceId, 'sourceId');

  final String sessionId;
  final String sourceId;
}

class CaptureMetadata {
  CaptureMetadata({
    required this.captureId,
    required this.deviceId,
    required this.sequence,
    required DateTime capturedAt,
    required this.byteLength,
    required String mimeType,
    required String sha256,
  }) : capturedAt = capturedAt.toUtc(),
       mimeType = _validateMediaType(mimeType),
       sha256 = _validateSha256(sha256) {
    if (sequence <= 0) {
      throw ArgumentError.value(sequence, 'sequence', 'Must be positive.');
    }
    if (byteLength <= 0) {
      throw ArgumentError.value(byteLength, 'byteLength', 'Must be positive.');
    }
  }

  final CaptureId captureId;
  final CaptureDeviceId deviceId;
  final int sequence;
  final DateTime capturedAt;
  final int byteLength;
  final String mimeType;
  final String sha256;
}

enum CaptureTriggerKind { manual, motion }

class CaptureRequest {
  CaptureRequest({
    required this.trigger,
    required DateTime triggeredAt,
    this.frameCount = 1,
    this.frameInterval = Duration.zero,
    this.preCaptureBuffer = Duration.zero,
  }) : triggeredAt = triggeredAt.toUtc() {
    if (frameCount <= 0) {
      throw ArgumentError.value(frameCount, 'frameCount', 'Must be positive.');
    }
    if (frameInterval.isNegative) {
      throw ArgumentError.value(
        frameInterval,
        'frameInterval',
        'Must not be negative.',
      );
    }
    if (preCaptureBuffer.isNegative) {
      throw ArgumentError.value(
        preCaptureBuffer,
        'preCaptureBuffer',
        'Must not be negative.',
      );
    }
  }

  final CaptureTriggerKind trigger;
  final DateTime triggeredAt;
  final int frameCount;
  final Duration frameInterval;
  final Duration preCaptureBuffer;
}

abstract interface class CaptureTrigger {
  CaptureRequest createRequest(DateTime triggeredAt);
}

enum CaptureFrameFormat { yuv420, bgra8888, jpeg }

class CaptureFramePlane {
  const CaptureFramePlane({
    required this.bytes,
    required this.rowStride,
    required this.pixelStride,
  });

  final Uint8List bytes;
  final int rowStride;
  final int pixelStride;
}

class CaptureFrame {
  CaptureFrame({
    required DateTime capturedAt,
    required this.width,
    required this.height,
    required this.format,
    required List<CaptureFramePlane> planes,
  }) : capturedAt = capturedAt.toUtc(),
       planes = List.unmodifiable(planes) {
    if (width <= 0 || height <= 0) {
      throw ArgumentError('Capture frame dimensions must be positive.');
    }
    if (this.planes.isEmpty) {
      throw ArgumentError.value(planes, 'planes', 'Must not be empty.');
    }
    for (final plane in this.planes) {
      if (plane.bytes.isEmpty ||
          plane.rowStride <= 0 ||
          plane.pixelStride <= 0) {
        throw ArgumentError.value(
          plane,
          'planes',
          'Contains an invalid plane.',
        );
      }
    }
  }

  final DateTime capturedAt;
  final int width;
  final int height;
  final CaptureFrameFormat format;
  final List<CaptureFramePlane> planes;
}

abstract interface class CapturePayload {
  int get byteLength;

  Stream<List<int>> openRead();
}

class CapturedPhoto {
  CapturedPhoto({required this.metadata, required this.payload}) {
    if (metadata.byteLength != payload.byteLength) {
      throw ArgumentError(
        'Capture metadata length must match the payload length.',
      );
    }
  }

  final CaptureMetadata metadata;
  final CapturePayload payload;
}

class CaptureReceipt {
  CaptureReceipt({
    required this.captureId,
    required String sha256,
    required DateTime receivedAt,
  }) : sha256 = _validateSha256(sha256),
       receivedAt = receivedAt.toUtc();

  final CaptureId captureId;
  final String sha256;
  final DateTime receivedAt;

  bool acknowledges(CaptureMetadata metadata) =>
      captureId == metadata.captureId && sha256 == metadata.sha256;
}

enum CaptureOutboxStatus {
  writing,
  queued,
  interrupted,
  awaitingExplicitAuthorization,
  authorizedForSession,
  awaitingReceipt,
  received,
}

class CaptureStorageLimits {
  static const defaultMaxPhotoBytes = 64 * 1024 * 1024;
  static const defaultQuotaBytes = 2 * 1024 * 1024 * 1024;

  CaptureStorageLimits({
    this.maxPhotoBytes = defaultMaxPhotoBytes,
    this.quotaBytes = defaultQuotaBytes,
  }) {
    if (maxPhotoBytes <= 0) {
      throw ArgumentError.value(
        maxPhotoBytes,
        'maxPhotoBytes',
        'Must be positive.',
      );
    }
    if (quotaBytes < maxPhotoBytes) {
      throw ArgumentError.value(
        quotaBytes,
        'quotaBytes',
        'Must be at least maxPhotoBytes.',
      );
    }
  }

  final int maxPhotoBytes;
  final int quotaBytes;
}

class CaptureOutboxEntry {
  const CaptureOutboxEntry({
    required this.captureId,
    required this.deviceId,
    required this.sequence,
    required this.capturedAt,
    required this.byteLength,
    required this.mimeType,
    required this.sha256,
    required this.status,
    this.relativePath,
    this.originBinding,
    this.resumeBinding,
  });

  final CaptureId captureId;
  final CaptureDeviceId deviceId;
  final int sequence;
  final DateTime capturedAt;
  final int byteLength;
  final String mimeType;
  final String sha256;
  final String? relativePath;
  final CaptureOutboxStatus status;
  final CaptureSessionBinding? originBinding;
  final CaptureSessionBinding? resumeBinding;

  CaptureMetadata get metadata => CaptureMetadata(
    captureId: captureId,
    deviceId: deviceId,
    sequence: sequence,
    capturedAt: capturedAt,
    byteLength: byteLength,
    mimeType: mimeType,
    sha256: sha256,
  );
}

enum CaptureStorageFailure {
  invalidSource,
  photoTooLarge,
  quotaExceeded,
  insufficientSpace,
  integrityMismatch,
  captureIdConflict,
  authorizationRequired,
  invalidReceipt,
  captureNotFound,
  writeFailed,
}

class CaptureStorageException implements Exception {
  const CaptureStorageException(this.failure, this.message, {this.cause});

  final CaptureStorageFailure failure;
  final String message;
  final Object? cause;

  @override
  String toString() => message;
}

abstract interface class CaptureSource {
  CaptureDeviceId get deviceId;

  Stream<CaptureFrame> get analysisFrames;

  Future<void> start();

  Stream<CapturedPhoto> capture(CaptureRequest request);

  Future<void> stop();
}
