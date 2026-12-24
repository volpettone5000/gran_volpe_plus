import 'dart:async';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_media/application/capture_coordinator.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';

void main() {
  test('manual trigger sends a captured photo through the archive', () async {
    final source = _FakeCaptureSource();
    final archive = _FakeCaptureArchive();
    final coordinator = CaptureCoordinator(source: source, archive: archive);

    final archived = await coordinator.capture(ManualCaptureTrigger());

    expect(source.requests, hasLength(1));
    expect(source.requests.single.trigger, CaptureTriggerKind.manual);
    expect(archive.photos, hasLength(1));
    expect(archive.photos.single.metadata.captureId.value, 'capture-1');
    expect(archived.single.captureId.value, 'capture-1');
  });

  test(
    'capture coordinator rejects overlapping triggers and recovers',
    () async {
      final source = _FakeCaptureSource(blockCapture: true);
      final archive = _FakeCaptureArchive();
      final coordinator = CaptureCoordinator(source: source, archive: archive);

      final firstCapture = coordinator.capture(ManualCaptureTrigger());
      await source.captureStarted.future;
      await expectLater(
        coordinator.capture(ManualCaptureTrigger()),
        throwsA(isA<StateError>()),
      );
      source.completeCapture();
      await firstCapture;

      source.blockCapture = false;
      source.captureStarted = Completer<void>();
      await coordinator.capture(ManualCaptureTrigger());
      expect(archive.photos, hasLength(2));
    },
  );

  test(
    'retains a photo when archiving fails and permits an explicit retry',
    () async {
      final source = _FakeCaptureSource();
      final archive = _RetryableCaptureArchive();
      final coordinator = CaptureCoordinator(source: source, archive: archive);

      await expectLater(
        coordinator.capture(const ManualCaptureTrigger()),
        throwsA(
          isA<CaptureArchiveException>().having(
            (error) => error.photo.metadata.captureId.value,
            'photo capture ID',
            'capture-1',
          ),
        ),
      );
      archive.fail = false;

      final entry = await coordinator.savePhoto(_photo());
      expect(entry.captureId.value, 'capture-1');
    },
  );
}

class _FakeCaptureSource implements CaptureSource {
  _FakeCaptureSource({this.blockCapture = false});

  bool blockCapture;
  Completer<void> captureStarted = Completer<void>();
  final _complete = Completer<void>();
  final requests = <CaptureRequest>[];

  @override
  CaptureDeviceId get deviceId => CaptureDeviceId('device-1');

  @override
  Stream<CaptureFrame> get analysisFrames => const Stream.empty();

  @override
  Future<void> start() async {}

  @override
  Future<void> stop() async {}

  @override
  Stream<CapturedPhoto> capture(CaptureRequest request) async* {
    requests.add(request);
    if (!captureStarted.isCompleted) captureStarted.complete();
    if (blockCapture) await _complete.future;
    yield _photo();
  }

  void completeCapture() {
    if (!_complete.isCompleted) _complete.complete();
  }
}

class _FakeCaptureArchive implements CaptureArchive {
  final photos = <CapturedPhoto>[];

  @override
  Future<CaptureOutboxEntry> save(CapturedPhoto photo) async {
    photos.add(photo);
    return CaptureOutboxEntry(
      captureId: photo.metadata.captureId,
      deviceId: photo.metadata.deviceId,
      sequence: photo.metadata.sequence,
      capturedAt: photo.metadata.capturedAt,
      byteLength: photo.metadata.byteLength,
      mimeType: photo.metadata.mimeType,
      sha256: photo.metadata.sha256,
      status: CaptureOutboxStatus.queued,
      relativePath: 'outbox/${photo.metadata.captureId.value}.image',
    );
  }
}

class _RetryableCaptureArchive implements CaptureArchive {
  bool fail = true;

  @override
  Future<CaptureOutboxEntry> save(CapturedPhoto photo) async {
    if (fail) {
      throw const CaptureStorageException(
        CaptureStorageFailure.insufficientSpace,
        'not enough storage',
      );
    }
    return CaptureOutboxEntry(
      captureId: photo.metadata.captureId,
      deviceId: photo.metadata.deviceId,
      sequence: photo.metadata.sequence,
      capturedAt: photo.metadata.capturedAt,
      byteLength: photo.metadata.byteLength,
      mimeType: photo.metadata.mimeType,
      sha256: photo.metadata.sha256,
      status: CaptureOutboxStatus.queued,
      relativePath: 'outbox/${photo.metadata.captureId.value}.image',
    );
  }
}

CapturedPhoto _photo() {
  final payload = Uint8List.fromList([1, 2, 3]);
  return CapturedPhoto(
    metadata: CaptureMetadata(
      captureId: CaptureId('capture-1'),
      deviceId: CaptureDeviceId('device-1'),
      sequence: 1,
      capturedAt: DateTime.utc(2026, 12, 22),
      byteLength: payload.length,
      mimeType: 'image/jpeg',
      sha256:
          '039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81',
    ),
    payload: _MemoryPayload(payload),
  );
}

class _MemoryPayload implements CapturePayload {
  _MemoryPayload(this._bytes);

  final Uint8List _bytes;

  @override
  int get byteLength => _bytes.length;

  @override
  Stream<List<int>> openRead() => Stream.value(_bytes);
}
