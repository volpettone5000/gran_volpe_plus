import 'dart:io';
import 'dart:developer' as developer;

import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';

import '../application/capture_coordinator.dart';
import '../application/capture_performance_diagnostics.dart';
import '../domain/capture_contracts.dart';
import 'capture_outbox_store.dart';
import 'local_camera_capture_source.dart';

class OutboxCaptureArchive implements CaptureArchive {
  OutboxCaptureArchive({required this.store, this.temporaryDirectory});

  final CaptureOutboxStore store;
  final Directory? temporaryDirectory;

  @override
  Future<CaptureOutboxEntry> save(CapturedPhoto photo) async {
    final payload = photo.payload;
    if (payload is FileCapturePayload) {
      final entry = await store.enqueueFile(
        sourceFile: payload.file,
        capturedAt: photo.metadata.capturedAt,
        mimeType: photo.metadata.mimeType,
        captureId: photo.metadata.captureId,
        metadata: photo.metadata,
      );
      try {
        await payload.file.delete();
      } on FileSystemException catch (error) {
        developer.log(
          'Fotografia archiviata, ma il file temporaneo della fotocamera '
          'non è stato rimosso.',
          name: 'capture_media.archive',
          error: error,
        );
      }
      return entry;
    }

    final tempDirectory = temporaryDirectory ?? await getTemporaryDirectory();
    await tempDirectory.create(recursive: true);
    final stagingDirectory = await tempDirectory.createTemp('capture_archive_');
    final staging = File(
      path.join(stagingDirectory.path, 'photo.capture.part'),
    );
    RandomAccessFile? output;
    var totalBytes = 0;
    try {
      output = await staging.open(mode: FileMode.write);
      await for (final chunk in payload.openRead()) {
        totalBytes += chunk.length;
        if (totalBytes > photo.metadata.byteLength) {
          throw const CaptureStorageException(
            CaptureStorageFailure.integrityMismatch,
            'Il payload supera la dimensione dichiarata.',
          );
        }
        await output.writeFrom(chunk);
      }
      await output.flush();
      await output.close();
      output = null;
      if (totalBytes != photo.metadata.byteLength) {
        throw const CaptureStorageException(
          CaptureStorageFailure.integrityMismatch,
          'Il payload non corrisponde alla dimensione dichiarata.',
        );
      }
      CapturePerformanceDiagnostics.instance.count('full_file_copies');
      return await store.enqueueFile(
        sourceFile: staging,
        capturedAt: photo.metadata.capturedAt,
        mimeType: photo.metadata.mimeType,
        captureId: photo.metadata.captureId,
        metadata: photo.metadata,
      );
    } on FileSystemException catch (error) {
      final message = error.message.toLowerCase();
      final insufficientSpace =
          error.osError?.errorCode == 28 ||
          error.osError?.errorCode == 112 ||
          message.contains('no space left') ||
          message.contains('not enough space') ||
          message.contains('disk full');
      throw CaptureStorageException(
        insufficientSpace
            ? CaptureStorageFailure.insufficientSpace
            : CaptureStorageFailure.writeFailed,
        insufficientSpace
            ? 'Spazio insufficiente per preparare la fotografia.'
            : 'Preparazione della fotografia non riuscita.',
        cause: error,
      );
    } finally {
      try {
        await output?.close();
      } on FileSystemException catch (error) {
        _logCleanupFailure(error);
      }
      try {
        await stagingDirectory.delete(recursive: true);
      } on FileSystemException catch (error) {
        _logCleanupFailure(error);
      }
    }
  }

  void _logCleanupFailure(FileSystemException error) {
    developer.log(
      'File temporanei di acquisizione non rimossi.',
      name: 'capture_media.archive',
      error: error,
    );
  }
}
