import 'dart:async';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:camera/camera.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_media/application/capture_performance_diagnostics.dart';
import 'package:gran_volpe_plus/features/capture_media/data/local_camera_capture_source.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:path/path.dart' as path;

void main() {
  late Directory temporaryDirectory;
  late File photoFile;
  late _FakeCameraBackend backend;
  late LocalCameraCaptureSource Function() createSource;
  var nextCapture = 0;

  setUp(() async {
    temporaryDirectory = await Directory.systemTemp.createTemp(
      'local_camera_source_',
    );
    photoFile = File(path.join(temporaryDirectory.path, 'photo.jpg'));
    await photoFile.writeAsBytes([1, 2, 3, 4]);
    backend = _FakeCameraBackend(photoFile);
    nextCapture = 0;
    createSource = () => LocalCameraCaptureSource(
      deviceId: CaptureDeviceId('device-1'),
      cameraBackendFactory: () => backend,
      metadataFactory:
          ({
            required File file,
            required DateTime capturedAt,
            required String mimeType,
          }) async {
            final bytes = await file.readAsBytes();
            nextCapture++;
            return CaptureMetadata(
              captureId: CaptureId('capture-$nextCapture'),
              deviceId: CaptureDeviceId('device-1'),
              sequence: nextCapture,
              capturedAt: capturedAt,
              byteLength: bytes.length,
              mimeType: mimeType,
              sha256: sha256.convert(bytes).toString(),
            );
          },
      clock: () => DateTime.utc(2026, 12, 22),
    );
  });

  tearDown(() async {
    await temporaryDirectory.delete(recursive: true);
  });

  test('maps photographic profiles to native camera resolution presets', () {
    expect(
      resolutionPresetForPhotoProfile(CapturePhotoProfile.economy),
      ResolutionPreset.high,
    );
    expect(
      resolutionPresetForPhotoProfile(CapturePhotoProfile.standard),
      ResolutionPreset.veryHigh,
    );
    expect(
      resolutionPresetForPhotoProfile(CapturePhotoProfile.highQuality),
      ResolutionPreset.max,
    );
  });

  test(
    'starts camera and emits a file-backed photo with complete metadata',
    () async {
      final source = createSource();
      await source.start();

      final photo = await source.capture(_manualRequest()).single;

      expect(photo.metadata.deviceId, source.deviceId);
      expect(photo.metadata.captureId.value, 'capture-1');
      expect(photo.metadata.sequence, 1);
      expect(photo.metadata.byteLength, 4);
      expect(photo.metadata.mimeType, 'image/jpeg');
      expect(photo.metadata.sha256, sha256.convert([1, 2, 3, 4]).toString());
      expect((photo.payload as FileCapturePayload).file.path, photoFile.path);
      expect(backend.captureCount, 1);
      await source.stop();
      expect(backend.disposeCount, 1);
    },
  );

  test(
    'diagnostics report JPEG byte length and dimensions from the header',
    () async {
      final jpegHeader = <int>[
        0xff,
        0xd8,
        0xff,
        0xc0,
        0x00,
        0x11,
        0x08,
        0x02,
        0xd0,
        0x05,
        0x00,
        0x03,
        0x01,
        0x11,
        0x00,
        0x02,
        0x11,
        0x00,
        0x03,
        0x11,
        0x00,
      ];
      await photoFile.writeAsBytes(jpegHeader);
      final diagnostics = CapturePerformanceDiagnostics.instance;
      diagnostics.beginCapture();
      final source = createSource();
      await source.start();

      final photo = await source.capture(_manualRequest()).single;

      expect(photo.metadata.byteLength, jpegHeader.length);
      expect(diagnostics.photoBytes, jpegHeader.length);
      expect(diagnostics.photoWidth, 1280);
      expect(diagnostics.photoHeight, 720);
      expect(diagnostics.milliseconds['camera_take_picture_ms'], isNotNull);
      expect(
        diagnostics.milliseconds['press_to_camera_complete_ms'],
        isNotNull,
      );
      await source.stop();
    },
  );

  test('rejects capture until started and releases after stop', () async {
    final source = createSource();

    await expectLater(
      source.capture(_manualRequest()).single,
      throwsA(isA<StateError>()),
    );

    await source.start();
    await source.stop();
    await expectLater(
      source.capture(_manualRequest()).single,
      throwsA(isA<StateError>()),
    );
    expect(backend.disposeCount, 1);
  });

  test('repeated start is idempotent and repeated stop is safe', () async {
    final source = createSource();

    await source.start();
    await source.start();
    await source.stop();
    await source.stop();

    expect(backend.startCount, 1);
    expect(backend.disposeCount, 1);
  });

  test(
    'stop waits for takePicture and a resumed start is serialized',
    () async {
      final gate = Completer<File>();
      backend.takePictureGate = gate;
      final source = createSource();
      await source.start();

      final capture = source.capture(_manualRequest()).single;
      await backend.captureStarted.future;
      final stop = source.stop();
      final resumedStart = source.start();
      await Future<void>.delayed(Duration.zero);

      expect(backend.disposeCount, 0);
      expect(backend.startCount, 1);
      gate.complete(photoFile);
      final photo = await capture;
      await stop;
      await resumedStart;

      expect(photo.metadata.captureId.value, 'capture-1');
      expect(backend.captureCount, 1);
      expect(backend.disposeCount, 1);
      expect(backend.startCount, 2);
      await source.stop();
      expect(backend.disposeCount, 2);
    },
  );

  test(
    'a second capture is rejected while the first capture is queued',
    () async {
      final gate = Completer<File>();
      backend.takePictureGate = gate;
      final source = createSource();
      await source.start();

      final firstCapture = source.capture(_manualRequest()).single;
      await backend.captureStarted.future;
      await expectLater(
        source.capture(_manualRequest()).single,
        throwsA(isA<StateError>()),
      );
      gate.complete(photoFile);
      await firstCapture;
      await source.stop();
    },
  );

  test('keeps already produced photos when a later frame fails', () async {
    final source = createSource();
    await source.start();
    backend.failOnCaptureNumber = 2;
    final received = <CapturedPhoto>[];
    final captureFailed = Completer<Object>();
    source
        .capture(
          CaptureRequest(
            trigger: CaptureTriggerKind.manual,
            triggeredAt: DateTime.utc(2026, 12, 22),
            frameCount: 2,
          ),
        )
        .listen(
          received.add,
          onError: (Object error) => captureFailed.complete(error),
        );

    expect(await captureFailed.future, isA<StateError>());
    expect(received, hasLength(1));
    expect(received.single.metadata.captureId.value, 'capture-1');
    await source.stop();
  });

  test('keeps already produced photos when a later frame fails', () async {
    final source = createSource();
    await source.start();
    backend.failOnCaptureNumber = 2;
    final received = <CapturedPhoto>[];
    final captureFailed = Completer<Object>();
    source
        .capture(
          CaptureRequest(
            trigger: CaptureTriggerKind.manual,
            triggeredAt: DateTime.utc(2026, 12, 22),
            frameCount: 2,
          ),
        )
        .listen(
          received.add,
          onError: (Object error) => captureFailed.complete(error),
        );

    expect(await captureFailed.future, isA<StateError>());
    expect(received, hasLength(1));
    expect(received.single.metadata.captureId.value, 'capture-1');
    await source.stop();
  });
}

CaptureRequest _manualRequest() => CaptureRequest(
  trigger: CaptureTriggerKind.manual,
  triggeredAt: DateTime.utc(2026, 12, 22),
);

class _FakeCameraBackend implements CameraBackend {
  _FakeCameraBackend(this.file);

  final File file;
  int startCount = 0;
  int captureCount = 0;
  int disposeCount = 0;
  int? failOnCaptureNumber;
  Completer<void> captureStarted = Completer<void>();
  Completer<File>? takePictureGate;

  @override
  Stream<CaptureFrame> get analysisFrames => const Stream.empty();

  @override
  Widget buildPreview() => const SizedBox.shrink();

  @override
  Future<File> takePicture() async {
    captureCount++;
    if (!captureStarted.isCompleted) captureStarted.complete();
    if (captureCount == failOnCaptureNumber) {
      throw StateError('injected later frame failure');
    }
    if (captureCount == failOnCaptureNumber) {
      throw StateError('injected later frame failure');
    }
    final gate = takePictureGate;
    if (gate != null) return gate.future;
    return file;
  }

  @override
  Future<void> start() async {
    startCount++;
  }

  @override
  Future<void> stop() async {
    disposeCount++;
  }
}
