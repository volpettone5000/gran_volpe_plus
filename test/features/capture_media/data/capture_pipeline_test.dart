import 'dart:io';

import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_media/application/capture_coordinator.dart';
import 'package:gran_volpe_plus/features/capture_media/data/capture_outbox_store.dart';
import 'package:gran_volpe_plus/features/capture_media/data/local_camera_capture_source.dart';
import 'package:gran_volpe_plus/features/capture_media/data/outbox_capture_archive.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test(
    'manual trigger stores original camera bytes in the durable outbox',
    () async {
      final temporaryDirectory = await Directory.systemTemp.createTemp(
        'capture_pipeline_',
      );
      final database = await RaceDatabase().open(
        databasePath: path.join(temporaryDirectory.path, 'race.db'),
      );
      final store = await CaptureOutboxStore.open(
        database: database,
        rootDirectory: Directory(
          path.join(temporaryDirectory.path, 'private_store'),
        ),
        identifierGenerator: _SequenceIds().next,
      );
      final cameraFile = File(
        path.join(temporaryDirectory.path, 'camera-original.jpg'),
      );
      await cameraFile.writeAsBytes([1, 3, 5, 7, 9]);
      final source = LocalCameraCaptureSource(
        deviceId: await store.getOrCreateDeviceId(),
        metadataFactory: store.createMetadataForFile,
        cameraBackendFactory: () => _FileCameraBackend(cameraFile),
        clock: () => DateTime.utc(2026, 12, 22, 15),
      );
      final coordinator = CaptureCoordinator(
        source: source,
        archive: OutboxCaptureArchive(
          store: store,
          temporaryDirectory: Directory(
            path.join(temporaryDirectory.path, 'staging'),
          ),
        ),
        clock: () => DateTime.utc(2026, 12, 22, 15),
      );

      try {
        await source.start();
        final entries = await coordinator.capture(const ManualCaptureTrigger());

        expect(entries, hasLength(1));
        expect(entries.single.status, CaptureOutboxStatus.queued);
        expect(entries.single.metadata.deviceId, source.deviceId);
        expect(entries.single.metadata.sequence, 1);
        final storedFile = await store.originalFile(entries.single.captureId);
        expect(await storedFile!.readAsBytes(), [1, 3, 5, 7, 9]);
        expect(await cameraFile.exists(), isFalse);
        expect(entries.single.metadata.sha256, isNotEmpty);
        expect(await store.usedBytes, 5);
      } finally {
        await source.stop();
        await database.close();
        await temporaryDirectory.delete(recursive: true);
      }
    },
  );
}

class _FileCameraBackend implements CameraBackend {
  _FileCameraBackend(this.file);

  final File file;

  @override
  Stream<CaptureFrame> get analysisFrames => const Stream.empty();

  @override
  Widget buildPreview() => const SizedBox.shrink();

  @override
  Future<File> takePicture() async => file;

  @override
  Future<void> start() async {}

  @override
  Future<void> stop() async {}
}

class _SequenceIds {
  var _sequence = 0;

  String next() => 'pipeline-${_sequence++}';
}
