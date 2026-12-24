import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_media/data/capture_outbox_store.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  group('CaptureOutboxStore', () {
    late Directory temporaryDirectory;
    late Database database;
    late Directory storeDirectory;

    setUp(() async {
      temporaryDirectory = await Directory.systemTemp.createTemp(
        'capture_outbox_',
      );
      storeDirectory = Directory(
        path.join(temporaryDirectory.path, 'private_store'),
      );
      database = await RaceDatabase().open(
        databasePath: path.join(temporaryDirectory.path, 'captures.db'),
      );
    });

    tearDown(() async {
      await database.close();
      await temporaryDirectory.delete(recursive: true);
    });

    test(
      'persists selected photo profile in the shared capture database',
      () async {
        final ids = _SequentialIds();
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: ids,
        );
        expect(await store.readPhotoProfile(), CapturePhotoProfile.standard);

        await store.writePhotoProfile(CapturePhotoProfile.economy);

        final reopened = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: ids,
        );
        expect(await reopened.readPhotoProfile(), CapturePhotoProfile.economy);
      },
    );

    test(
      'persists device identity, capture IDs and sequence across restart',
      () async {
        final ids = _SequentialIds();
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: ids,
        );
        final deviceId = await store.getOrCreateDeviceId();
        final source = await _writeSource(temporaryDirectory, 'photo.jpg', [
          1,
          2,
          3,
        ]);
        final first = await store.enqueueFile(
          sourceFile: source,
          capturedAt: DateTime.utc(2026, 12, 22, 14),
          mimeType: 'image/jpeg',
        );

        final reopened = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: ids,
        );
        final second = await reopened.enqueueFile(
          sourceFile: source,
          capturedAt: DateTime.utc(2026, 12, 22, 14, 1),
          mimeType: 'image/jpeg',
        );

        expect(await reopened.getOrCreateDeviceId(), deviceId);
        expect(first.deviceId, deviceId);
        expect(second.deviceId, deviceId);
        expect(first.captureId, isNot(second.captureId));
        expect(first.sequence, 1);
        expect(second.sequence, 2);
        expect(await reopened.usedBytes, 6);
        final original = await reopened.originalFile(first.captureId);
        expect(await original!.readAsBytes(), [1, 2, 3]);
        expect(
          (await storeDirectory.list(recursive: true).toList())
              .whereType<File>()
              .any((file) => file.path.endsWith('.part')),
          isFalse,
        );
        final outboxColumns = await database.rawQuery(
          'PRAGMA table_info(capture_outbox)',
        );
        expect(
          outboxColumns.map((column) => column['name']),
          isNot(contains('pairing_token')),
        );
      },
    );

    test('reserves and persists source-created capture metadata', () async {
      final store = await _openStore(
        database: database,
        storeDirectory: storeDirectory,
        ids: _SequentialIds(),
      );
      final source = await _writeSource(
        temporaryDirectory,
        'source-metadata.jpg',
        [9, 8, 7],
      );
      final metadata = await store.createMetadataForFile(
        file: source,
        capturedAt: DateTime.utc(2026, 12, 22, 14),
        mimeType: 'image/jpeg',
      );

      final entry = await store.enqueueFile(
        sourceFile: source,
        capturedAt: metadata.capturedAt,
        mimeType: metadata.mimeType,
        metadata: metadata,
      );

      expect(entry.metadata.captureId, metadata.captureId);
      expect(entry.metadata.deviceId, metadata.deviceId);
      expect(entry.metadata.sequence, metadata.sequence);
      expect(entry.metadata.sha256, metadata.sha256);
      expect(entry.metadata.byteLength, metadata.byteLength);
    });

    test(
      'recovers an interrupted write using its original ID and source',
      () async {
        var sourceReads = 0;
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
          sourceFileReader: (file) {
            sourceReads++;
            if (sourceReads == 2) return _failAfterFirstChunk(file);
            return file.openRead();
          },
        );
        final source = await _writeSource(
          temporaryDirectory,
          'interrupted.jpg',
          [1, 2, 3, 4, 5, 6],
        );

        await expectLater(
          store.enqueueFile(
            sourceFile: source,
            capturedAt: DateTime.utc(2026),
            mimeType: 'image/jpeg',
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.writeFailed,
            ),
          ),
        );
        final interrupted = (await store.pendingCaptures()).single;
        expect(interrupted.status, CaptureOutboxStatus.interrupted);
        expect(await source.exists(), isTrue);

        final reopened = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
        );
        final recovered = await reopened.capture(interrupted.captureId);
        final original = await reopened.originalFile(interrupted.captureId);

        expect(
          reopened.startupRecovery.recoveredCaptureIds,
          contains(interrupted.captureId),
        );
        expect(recovered!.captureId, interrupted.captureId);
        expect(recovered.sequence, interrupted.sequence);
        expect(recovered.status, CaptureOutboxStatus.queued);
        expect(await original!.readAsBytes(), [1, 2, 3, 4, 5, 6]);
      },
    );

    test(
      'reports insufficient filesystem space and preserves the source',
      () async {
        var sourceReads = 0;
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
          sourceFileReader: (file) {
            sourceReads++;
            if (sourceReads == 2) {
              return Stream<List<int>>.error(
                FileSystemException(
                  'No space left on device',
                  file.path,
                  const OSError('No space left on device', 28),
                ),
              );
            }
            return file.openRead();
          },
        );
        final source = await _writeSource(temporaryDirectory, 'disk_full.jpg', [
          7,
          8,
          9,
        ]);

        await expectLater(
          store.enqueueFile(
            sourceFile: source,
            capturedAt: DateTime.utc(2026),
            mimeType: 'image/jpeg',
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.insufficientSpace,
            ),
          ),
        );
        expect(await source.readAsBytes(), [7, 8, 9]);
        expect(
          (await store.pendingCaptures()).single.status,
          CaptureOutboxStatus.interrupted,
        );
      },
    );

    test(
      'enforces image and configurable quota limits before importing',
      () async {
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
          limits: CaptureStorageLimits(maxPhotoBytes: 4, quotaBytes: 5),
        );
        final firstSource = await _writeSource(
          temporaryDirectory,
          'within-quota.jpg',
          [1, 2, 3, 4],
        );
        await store.enqueueFile(
          sourceFile: firstSource,
          capturedAt: DateTime.utc(2026),
          mimeType: 'image/jpeg',
        );
        final quotaSource = await _writeSource(
          temporaryDirectory,
          'quota-exceeded.jpg',
          [5, 6],
        );
        final largeSource = await _writeSource(
          temporaryDirectory,
          'too-large.jpg',
          [7, 8, 9, 10, 11],
        );

        await expectLater(
          store.enqueueFile(
            sourceFile: quotaSource,
            capturedAt: DateTime.utc(2026),
            mimeType: 'image/jpeg',
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.quotaExceeded,
            ),
          ),
        );
        await expectLater(
          store.enqueueFile(
            sourceFile: largeSource,
            capturedAt: DateTime.utc(2026),
            mimeType: 'image/jpeg',
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.photoTooLarge,
            ),
          ),
        );
        expect(await quotaSource.exists(), isTrue);
        expect(await store.usedBytes, 4);
        await expectLater(
          store.updateStorageLimits(
            CaptureStorageLimits(maxPhotoBytes: 3, quotaBytes: 3),
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.quotaExceeded,
            ),
          ),
        );
        await store.updateStorageLimits(
          CaptureStorageLimits(maxPhotoBytes: 4, quotaBytes: 8),
        );

        final reopened = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
        );
        expect(
          await reopened.getStorageLimits(),
          isA<CaptureStorageLimits>()
              .having((limits) => limits.maxPhotoBytes, 'maxPhotoBytes', 4)
              .having((limits) => limits.quotaBytes, 'quotaBytes', 8),
        );
      },
    );

    test(
      'treats a repeated capture ID as idempotent and rejects conflicts',
      () async {
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
        );
        final source = await _writeSource(temporaryDirectory, 'duplicate.jpg', [
          1,
          2,
          3,
        ]);
        final captureId = CaptureId('capture-retry');
        final first = await store.enqueueFile(
          sourceFile: source,
          capturedAt: DateTime.utc(2026),
          mimeType: 'image/jpeg',
          captureId: captureId,
        );
        final retry = await store.enqueueFile(
          sourceFile: source,
          capturedAt: DateTime.utc(2026, 12, 23),
          mimeType: 'image/jpeg',
          captureId: captureId,
        );

        expect(retry.captureId, first.captureId);
        expect(retry.sequence, first.sequence);
        expect(await store.pendingCaptures(), hasLength(1));

        final conflictingSource = await _writeSource(
          temporaryDirectory,
          'different.jpg',
          [3, 2, 1],
        );
        await expectLater(
          store.enqueueFile(
            sourceFile: conflictingSource,
            capturedAt: DateTime.utc(2026),
            mimeType: 'image/jpeg',
            captureId: captureId,
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.captureIdConflict,
            ),
          ),
        );
      },
    );

    test(
      'requires explicit reauthorization after restart and valid receipt',
      () async {
        final ids = _SequentialIds();
        final originalBinding = CaptureSessionBinding(
          sessionId: 'session-old',
          sourceId: 'source-old',
        );
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: ids,
        );
        final source = await _writeSource(temporaryDirectory, 'queued.jpg', [
          2,
          4,
          6,
        ]);
        final capture = await store.enqueueFile(
          sourceFile: source,
          capturedAt: DateTime.utc(2026),
          mimeType: 'image/jpeg',
          originBinding: originalBinding,
        );
        expect(capture.status, CaptureOutboxStatus.authorizedForSession);

        final reopened = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: ids,
        );
        var pending = (await reopened.pendingCaptures()).single;
        expect(
          pending.status,
          CaptureOutboxStatus.awaitingExplicitAuthorization,
        );
        expect(pending.originBinding!.sourceId, 'source-old');
        expect(pending.resumeBinding, isNull);
        final newBinding = CaptureSessionBinding(
          sessionId: 'session-new',
          sourceId: 'source-new',
        );

        await expectLater(
          reopened.markAwaitingReceipt(
            captureId: capture.captureId,
            binding: newBinding,
          ),
          throwsA(isA<CaptureStorageException>()),
        );
        expect(await reopened.originalFile(capture.captureId), isNotNull);

        await reopened.authorizePendingCaptures(
          deviceId: capture.deviceId,
          binding: newBinding,
          captureIds: [capture.captureId],
        );
        pending = (await reopened.pendingCaptures()).single;
        expect(pending.status, CaptureOutboxStatus.authorizedForSession);
        expect(pending.resumeBinding!.sourceId, 'source-new');
        expect(pending.originBinding!.sourceId, 'source-old');

        await reopened.markAwaitingReceipt(
          captureId: capture.captureId,
          binding: newBinding,
        );
        final invalidReceipt = CaptureReceipt(
          captureId: capture.captureId,
          sha256: '0' * 64,
          receivedAt: DateTime.utc(2026),
        );
        await expectLater(
          reopened.acknowledgeReceipt(
            receipt: invalidReceipt,
            binding: newBinding,
          ),
          throwsA(
            isA<CaptureStorageException>().having(
              (error) => error.failure,
              'failure',
              CaptureStorageFailure.invalidReceipt,
            ),
          ),
        );
        expect(await reopened.originalFile(capture.captureId), isNotNull);

        await reopened.acknowledgeReceipt(
          receipt: CaptureReceipt(
            captureId: capture.captureId,
            sha256: capture.sha256,
            receivedAt: DateTime.utc(2026, 12, 22, 15),
          ),
          binding: newBinding,
        );
        expect(await reopened.originalFile(capture.captureId), isNull);
        expect(
          (await reopened.capture(capture.captureId))!.status,
          CaptureOutboxStatus.received,
        );
        expect(await reopened.usedBytes, 0);
      },
    );

    test('a manual send explicitly authorizes a new queued capture and binds it to the session', () async {
      final store = await _openStore(
        database: database,
        storeDirectory: storeDirectory,
        ids: _SequentialIds(),
      );
      final source = await _writeSource(temporaryDirectory, 'manual.jpg', [
        8,
        6,
        4,
      ]);
      final capture = await store.enqueueFile(
        sourceFile: source,
        capturedAt: DateTime.utc(2026),
        mimeType: 'image/jpeg',
      );
      expect(capture.status, CaptureOutboxStatus.queued);

      final binding = CaptureSessionBinding(
        sessionId: 'session-manual',
        sourceId: 'source-manual',
      );
      await store.authorizePendingCaptures(
        deviceId: capture.deviceId,
        binding: binding,
        captureIds: [capture.captureId],
      );
      final authorized = (await store.capture(capture.captureId))!;
      expect(authorized.status, CaptureOutboxStatus.authorizedForSession);
      expect(authorized.originBinding!.sessionId, binding.sessionId);
      expect(authorized.resumeBinding!.sourceId, binding.sourceId);

      final reopened = await _openStore(
        database: database,
        storeDirectory: storeDirectory,
        ids: _SequentialIds(),
      );
      expect(
        (await reopened.capture(capture.captureId))!.status,
        CaptureOutboxStatus.awaitingExplicitAuthorization,
      );
      expect(await reopened.originalFile(capture.captureId), isNotNull);
    });

    test(
      'startup recovery flags modified originals without deleting them',
      () async {
        final store = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
        );
        final source = await _writeSource(temporaryDirectory, 'integrity.jpg', [
          1,
          3,
          5,
        ]);
        final entry = await store.enqueueFile(
          sourceFile: source,
          capturedAt: DateTime.utc(2026),
          mimeType: 'image/jpeg',
        );
        final original = (await store.originalFile(entry.captureId))!;
        await original.writeAsBytes([5, 3, 1], flush: true);

        final reopened = await _openStore(
          database: database,
          storeDirectory: storeDirectory,
          ids: _SequentialIds(),
        );
        final recovered = await reopened.capture(entry.captureId);

        expect(reopened.startupRecovery.interruptedCaptureIds, [
          entry.captureId,
        ]);
        expect(recovered!.status, CaptureOutboxStatus.interrupted);
        expect(await original.exists(), isTrue);
        expect(await original.readAsBytes(), [5, 3, 1]);
      },
    );
  });
}

Future<CaptureOutboxStore> _openStore({
  required Database database,
  required Directory storeDirectory,
  required _SequentialIds ids,
  CaptureStorageLimits? limits,
  CaptureSourceFileReader? sourceFileReader,
}) {
  return CaptureOutboxStore.open(
    database: database,
    rootDirectory: storeDirectory,
    initialLimits: limits,
    identifierGenerator: ids.next,
    sourceFileReader: sourceFileReader,
  );
}

Future<File> _writeSource(
  Directory directory,
  String name,
  List<int> bytes,
) async {
  final file = File(path.join(directory.path, name));
  await file.writeAsBytes(bytes, flush: true);
  return file;
}

Stream<List<int>> _failAfterFirstChunk(File file) async* {
  yield [1, 2];
  throw FileSystemException('Simulated interrupted read', file.path);
}

class _SequentialIds {
  var _next = 0;

  String next() => 'generated-${_next++}';
}
