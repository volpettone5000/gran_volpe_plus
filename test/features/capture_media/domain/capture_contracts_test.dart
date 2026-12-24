import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';

void main() {
  group('capture identities', () {
    test('device and capture identifiers are distinct opaque values', () {
      final deviceId = CaptureDeviceId('device-abc');
      final captureId = CaptureId('capture-abc');
      final binding = CaptureSessionBinding(
        sessionId: 'session-123',
        sourceId: 'source-456',
      );

      expect(deviceId.value, 'device-abc');
      expect(captureId.value, 'capture-abc');
      expect(deviceId, CaptureDeviceId('device-abc'));
      expect(binding.sessionId, isNot(binding.sourceId));
      expect(() => CaptureDeviceId('../bad'), throwsArgumentError);
      expect(() => CaptureId(''), throwsArgumentError);
    });
  });

  group('capture metadata and receipts', () {
    test('normalizes time and digest and matches a receipt to the capture', () {
      final metadata = CaptureMetadata(
        captureId: CaptureId('capture-abc'),
        deviceId: CaptureDeviceId('device-abc'),
        sequence: 1,
        capturedAt: DateTime.utc(2026, 12, 22, 14),
        byteLength: 4,
        mimeType: 'IMAGE/JPEG',
        sha256: 'A' * 64,
      );
      final receipt = CaptureReceipt(
        captureId: CaptureId('capture-abc'),
        sha256: 'a' * 64,
        receivedAt: DateTime.utc(2026, 12, 22, 14, 1),
      );

      expect(metadata.capturedAt.isUtc, isTrue);
      expect(metadata.mimeType, 'image/jpeg');
      expect(metadata.sha256, 'a' * 64);
      expect(receipt.acknowledges(metadata), isTrue);
      expect(
        CaptureReceipt(
          captureId: CaptureId('capture-other'),
          sha256: 'a' * 64,
          receivedAt: DateTime.utc(2026),
        ).acknowledges(metadata),
        isFalse,
      );
    });

    test('rejects invalid metadata and mismatched payload lengths', () {
      expect(
        () => CaptureMetadata(
          captureId: CaptureId('capture-abc'),
          deviceId: CaptureDeviceId('device-abc'),
          sequence: 0,
          capturedAt: DateTime.utc(2026),
          byteLength: 1,
          mimeType: 'image/jpeg',
          sha256: 'a' * 64,
        ),
        throwsArgumentError,
      );
      expect(
        () => CaptureMetadata(
          captureId: CaptureId('capture-abc'),
          deviceId: CaptureDeviceId('device-abc'),
          sequence: 1,
          capturedAt: DateTime.utc(2026),
          byteLength: 1,
          mimeType: 'text/plain',
          sha256: 'a' * 64,
        ),
        throwsArgumentError,
      );
      expect(
        () => CaptureMetadata(
          captureId: CaptureId('capture-abc'),
          deviceId: CaptureDeviceId('device-abc'),
          sequence: 1,
          capturedAt: DateTime.utc(2026),
          byteLength: 1,
          mimeType: 'image/jpeg',
          sha256: 'invalid',
        ),
        throwsArgumentError,
      );
      expect(
        () => CapturedPhoto(
          metadata: _metadata(byteLength: 2),
          payload: _Payload([1]),
        ),
        throwsArgumentError,
      );
    });
  });

  group('capture pipeline requests', () {
    test(
      'supports manual and future motion requests with bounded burst data',
      () {
        final manualRequest = CaptureRequest(
          trigger: CaptureTriggerKind.manual,
          triggeredAt: DateTime.utc(2026, 12, 22),
        );
        final motionRequest = CaptureRequest(
          trigger: CaptureTriggerKind.motion,
          triggeredAt: DateTime.utc(2026, 12, 22),
          frameCount: 3,
          frameInterval: const Duration(milliseconds: 250),
          preCaptureBuffer: const Duration(seconds: 2),
        );

        expect(manualRequest.frameCount, 1);
        expect(motionRequest.frameCount, 3);
        expect(motionRequest.frameInterval, const Duration(milliseconds: 250));
        expect(motionRequest.preCaptureBuffer, const Duration(seconds: 2));
        expect(
          () => CaptureRequest(
            trigger: CaptureTriggerKind.manual,
            triggeredAt: DateTime.utc(2026),
            frameCount: 0,
          ),
          throwsArgumentError,
        );
      },
    );

    test(
      'rejects malformed frame data before it reaches a future analyzer',
      () {
        expect(
          () => CaptureFrame(
            capturedAt: DateTime.utc(2026),
            width: 0,
            height: 1,
            format: CaptureFrameFormat.yuv420,
            planes: [
              CaptureFramePlane(
                bytes: Uint8List.fromList([1]),
                rowStride: 1,
                pixelStride: 1,
              ),
            ],
          ),
          throwsArgumentError,
        );
        expect(
          () => CaptureFrame(
            capturedAt: DateTime.utc(2026),
            width: 1,
            height: 1,
            format: CaptureFrameFormat.yuv420,
            planes: const [],
          ),
          throwsArgumentError,
        );
      },
    );
  });
}

CaptureMetadata _metadata({required int byteLength}) => CaptureMetadata(
  captureId: CaptureId('capture-abc'),
  deviceId: CaptureDeviceId('device-abc'),
  sequence: 1,
  capturedAt: DateTime.utc(2026, 12, 22),
  byteLength: byteLength,
  mimeType: 'image/jpeg',
  sha256: 'a' * 64,
);

class _Payload implements CapturePayload {
  _Payload(List<int> bytes) : _bytes = bytes;

  final List<int> _bytes;

  @override
  int get byteLength => _bytes.length;

  @override
  Stream<List<int>> openRead() => Stream.value(_bytes);
}
