import 'dart:async';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_media/application/capture_performance_diagnostics.dart';
import 'package:gran_volpe_plus/features/capture_media/data/capture_inbox_store.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  late Directory temporaryDirectory;
  late Directory inboxDirectory;
  late Database database;
  late CaptureInboxStore store;
  var now = DateTime.utc(2026, 12, 22, 12);

  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  setUp(() async {
    temporaryDirectory = await Directory.systemTemp.createTemp(
      'capture_inbox_',
    );
    inboxDirectory = Directory(path.join(temporaryDirectory.path, 'inbox'));
    database = await RaceDatabase().open(
      databasePath: path.join(temporaryDirectory.path, 'races.db'),
    );
    now = DateTime.utc(2026, 12, 22, 12);
    store = await _openStore(database, inboxDirectory, clock: () => now);
  });

  tearDown(() async {
    await database.close();
    await temporaryDirectory.delete(recursive: true);
  });

  test(
    'streams and persists bytes, metadata, source identity and receipt',
    () async {
      final bytes = List<int>.generate(4096, (index) => index % 251);
      final metadata = _metadata('capture-one', bytes);

      final receipt = await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'approved-source-7',
        body: _chunks(bytes, 73),
      );
      final entry = (await store.get(metadata.captureId))!;

      expect(receipt.acknowledges(metadata), isTrue);
      expect(await entry.file.readAsBytes(), bytes);
      expect(entry.authenticatedSourceId, 'approved-source-7');
      expect(entry.metadata.deviceId.value, 'untrusted-device-label');
      expect(entry.receivedAt, receipt.receivedAt);
      expect(await store.usedBytes, bytes.length);
    },
  );

  test(
    'receives an image larger than one MiB without a whole-body buffer',
    () async {
      final bytes = List<int>.generate(1_200_123, (index) => index % 239);
      final metadata = _metadata('capture-large', bytes);

      final receipt = await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-large',
        body: _chunks(bytes, 8191),
      );

      expect(receipt.acknowledges(metadata), isTrue);
      expect(
        (await store.get(metadata.captureId))!.file.lengthSync(),
        bytes.length,
      );
    },
  );

  test('reports host JPEG dimensions after durable receipt', () async {
    final jpegHeader = [
      0xff,
      0xd8,
      0xff,
      0xc0,
      0x00,
      0x0b,
      0x08,
      0x02,
      0xd0,
      0x05,
      0x00,
      0x03,
      0x01,
      0x11,
      0x00,
    ];
    final metadata = _metadata('capture-dimensions', jpegHeader);

    await store.receive(
      metadata: metadata,
      authenticatedSourceId: 'source-dimensions',
      body: Stream.value(jpegHeader),
    );

    final diagnostics = CapturePerformanceDiagnostics.instance;
    expect(diagnostics.photoBytes, jpegHeader.length);
    expect(diagnostics.photoWidth, 1280);
    expect(diagnostics.photoHeight, 720);
  });

  test(
    'rejects a wrong hash or byte length and never returns a receipt',
    () async {
      final bytes = [1, 2, 3, 4, 5];
      final wrongHash = _metadata(
        'capture-bad-hash',
        bytes,
        hashBytes: [5, 4, 3],
      );
      await expectLater(
        store.receive(
          metadata: wrongHash,
          authenticatedSourceId: 'source-1',
          body: Stream.value(bytes),
        ),
        throwsA(_failure(CaptureInboxFailure.integrityMismatch)),
      );

      final expectedFour = _metadata('capture-short', [1, 2, 3, 4]);
      await expectLater(
        store.receive(
          metadata: expectedFour,
          authenticatedSourceId: 'source-1',
          body: Stream.value([1, 2, 3]),
        ),
        throwsA(_failure(CaptureInboxFailure.integrityMismatch)),
      );
      expect(await store.get(wrongHash.captureId), isNull);
      expect(await store.get(expectedFour.captureId), isNull);
      expect(
        await database.query(
          'capture_source_identity',
          where: 'authenticated_source_id = ?',
          whereArgs: ['source-1'],
        ),
        isEmpty,
      );

      final validRetry = _metadata('capture-after-invalid-request', bytes);
      expect(
        (await store.receive(
          metadata: validRetry,
          authenticatedSourceId: 'source-1',
          body: Stream.value(bytes),
        )).acknowledges(validRetry),
        isTrue,
      );
      expect(
        (await database.query(
          'capture_source_identity',
          where: 'authenticated_source_id = ?',
          whereArgs: ['source-1'],
        )).single['device_id'],
        validRetry.deviceId.value,
      );
    },
  );

  test(
    'enforces image maximum and quota including active reservations',
    () async {
      await store.updateLimits(
        CaptureInboxLimits(maxPhotoBytes: 8, quotaBytes: 10),
      );
      final tooLarge = _metadata('capture-too-large', List.filled(9, 1));
      await expectLater(
        store.receive(
          metadata: tooLarge,
          authenticatedSourceId: 'source-1',
          body: Stream.value(List.filled(9, 1)),
        ),
        throwsA(_failure(CaptureInboxFailure.photoTooLarge)),
      );

      final gate = Completer<void>();
      final firstBytes = [1, 2, 3, 4, 5, 6];
      final first = store.receive(
        metadata: _metadata('capture-reserved', firstBytes),
        authenticatedSourceId: 'source-1',
        body: _delayedChunks(firstBytes, gate.future),
      );
      await _waitForReservations(database, 1);
      final secondBytes = [7, 8, 9, 10, 11];
      await expectLater(
        store.receive(
          metadata: _metadata('capture-over-quota', secondBytes),
          authenticatedSourceId: 'source-2',
          body: Stream.value(secondBytes),
        ),
        throwsA(_failure(CaptureInboxFailure.quotaExceeded)),
      );
      gate.complete();
      await first;
    },
  );

  test(
    'same capture ID is idempotent and preserves its first receipt time',
    () async {
      final bytes = [8, 6, 4, 2];
      final metadata = _metadata('capture-repeat', bytes);
      final first = await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.value(bytes),
      );
      now = now.add(const Duration(minutes: 5));
      final duplicate = await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.error(StateError('duplicate body must not be read')),
      );

      expect(duplicate.receivedAt, first.receivedAt);
      expect(await store.usedBytes, bytes.length);
    },
  );

  test(
    'capture ID conflicts on incompatible metadata or source identity',
    () async {
      final bytes = [1, 9, 1];
      final metadata = _metadata('capture-conflict', bytes);
      await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.value(bytes),
      );
      final differentHash = _metadata('capture-conflict', [3, 3, 3]);
      await expectLater(
        store.receive(
          metadata: differentHash,
          authenticatedSourceId: 'source-1',
          body: Stream.value([3, 3, 3]),
        ),
        throwsA(_failure(CaptureInboxFailure.captureIdConflict)),
      );
      await expectLater(
        store.receive(
          metadata: metadata,
          authenticatedSourceId: 'source-2',
          body: Stream.value(bytes),
        ),
        throwsA(_failure(CaptureInboxFailure.captureIdConflict)),
      );
      final otherCapture = _metadata('capture-device-binding-conflict', [
        7,
        7,
        7,
      ], deviceId: 'different-device');
      await expectLater(
        store.receive(
          metadata: otherCapture,
          authenticatedSourceId: 'source-1',
          body: Stream.value([7, 7, 7]),
        ),
        throwsA(_failure(CaptureInboxFailure.captureIdConflict)),
      );
    },
  );

  test('concurrent identical receives share one durable result', () async {
    final bytes = List<int>.generate(128 * 1024, (index) => index % 251);
    final metadata = _metadata('capture-concurrent-same', bytes);
    final gate = Completer<void>();
    final first = store.receive(
      metadata: metadata,
      authenticatedSourceId: 'source-1',
      body: _delayedChunks(bytes, gate.future),
    );
    await _waitForReservations(database, 1);
    final second = store.receive(
      metadata: metadata,
      authenticatedSourceId: 'source-1',
      body: Stream.error(StateError('the duplicate stream must not be read')),
    );
    gate.complete();
    final receipts = await Future.wait([first, second]);

    expect(receipts[0].receivedAt, receipts[1].receivedAt);
    expect(await store.entries(), hasLength(1));
  });

  test('different concurrent captures reserve quota atomically', () async {
    await store.updateLimits(
      CaptureInboxLimits(maxPhotoBytes: 8, quotaBytes: 10),
    );
    final gate = Completer<void>();
    final firstBytes = [1, 2, 3, 4, 5, 6];
    final first = store.receive(
      metadata: _metadata('capture-concurrent-a', firstBytes),
      authenticatedSourceId: 'source-1',
      body: _delayedChunks(firstBytes, gate.future),
    );
    await _waitForReservations(database, 1);
    final secondBytes = [7, 8, 9, 10, 11];
    await expectLater(
      store.receive(
        metadata: _metadata('capture-concurrent-b', secondBytes),
        authenticatedSourceId: 'source-2',
        body: Stream.value(secondBytes),
      ),
      throwsA(_failure(CaptureInboxFailure.quotaExceeded)),
    );
    gate.complete();
    await first;
    expect(await store.usedBytes, firstBytes.length);
  });

  test(
    'interrupted stream is not acknowledged and startup recovery clears it',
    () async {
      final bytes = [1, 2, 3, 4, 5];
      final metadata = _metadata('capture-interrupted', bytes);
      await expectLater(
        store.receive(
          metadata: metadata,
          authenticatedSourceId: 'source-1',
          body: Stream<List<int>>.error(const SocketException('disconnected')),
        ),
        throwsA(_failure(CaptureInboxFailure.writeFailed)),
      );
      expect(await store.get(metadata.captureId), isNull);

      // Simulate a v8 binding written by the previous reservation-first path.
      await database.insert('capture_source_identity', {
        'authenticated_source_id': 'source-1',
        'device_id': metadata.deviceId.value,
        'bound_at': now.toIso8601String(),
      });

      store = await _openStore(database, inboxDirectory, clock: () => now);
      expect(store.startupRecovery.removedIncompleteCaptureIds, [
        metadata.captureId,
      ]);
      expect(await store.usedBytes, 0);
      expect(await database.query('capture_source_identity'), isEmpty);
      final retry = await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.value(bytes),
      );
      expect(retry.acknowledges(metadata), isTrue);

      store = await _openStore(database, inboxDirectory, clock: () => now);
      final duplicateAfterRestart = await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.value(bytes),
      );
      expect(duplicateAfterRestart.captureId, retry.captureId);
      expect(duplicateAfterRestart.sha256, retry.sha256);
      expect(duplicateAfterRestart.receivedAt, retry.receivedAt);
      await expectLater(
        store.receive(
          metadata: _metadata(
            'capture-new-after-restart',
            bytes,
            deviceId: 'different-device',
          ),
          authenticatedSourceId: 'source-1',
          body: Stream.value(bytes),
        ),
        throwsA(_failure(CaptureInboxFailure.captureIdConflict)),
      );
    },
  );

  test(
    'recovery completes a promoted file and retains its original receipt',
    () async {
      final bytes = [10, 20, 30];
      final metadata = _metadata('capture-promoted', bytes);
      await database.insert('capture_inbox', {
        'capture_id': metadata.captureId.value,
        'authenticated_source_id': 'source-1',
        'declared_device_id': metadata.deviceId.value,
        'sequence': metadata.sequence,
        'captured_at': metadata.capturedAt.toIso8601String(),
        'mime_type': metadata.mimeType,
        'byte_length': metadata.byteLength,
        'sha256': metadata.sha256,
        'relative_path': path.join(
          'photos',
          '${metadata.captureId.value}.image',
        ),
        'staging_path': path.join(
          'staging',
          '${metadata.captureId.value}.part',
        ),
        'state': 'receiving',
        'received_at': null,
        'created_at': now.toIso8601String(),
        'updated_at': now.toIso8601String(),
      });
      final finalFile = File(
        path.join(
          inboxDirectory.path,
          'photos',
          '${metadata.captureId.value}.image',
        ),
      );
      await finalFile.parent.create(recursive: true);
      await finalFile.writeAsBytes(bytes);

      now = now.add(const Duration(seconds: 10));
      final recovery = await store.recover();
      final entry = (await store.get(metadata.captureId))!;
      expect(recovery.recoveredCaptureIds, [metadata.captureId]);
      expect(entry.receivedAt, now);
    },
  );

  test(
    'missing or corrupted received files never produce duplicate receipts',
    () async {
      final bytes = [4, 4, 2];
      final metadata = _metadata('capture-corrupt', bytes);
      await store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.value(bytes),
      );
      final entry = (await store.get(metadata.captureId))!;
      await entry.file.writeAsBytes([9, 9, 9]);
      await expectLater(
        store.receive(
          metadata: metadata,
          authenticatedSourceId: 'source-1',
          body: Stream.value(bytes),
        ),
        throwsA(_failure(CaptureInboxFailure.persistedFileUnavailable)),
      );
      final recovery = await store.recover();
      expect(recovery.issues, isNotEmpty);
    },
  );

  test('write failure leaves no receipt and can be retried', () async {
    final bytes = [1, 2, 3];
    final metadata = _metadata('capture-persist-failure', bytes);
    await database.execute('''
      CREATE TRIGGER reject_inbox_complete
      BEFORE UPDATE OF state ON capture_inbox
      WHEN NEW.state = 'received'
      BEGIN SELECT RAISE(FAIL, 'injected database error'); END
    ''');
    await expectLater(
      store.receive(
        metadata: metadata,
        authenticatedSourceId: 'source-1',
        body: Stream.value(bytes),
      ),
      throwsA(_failure(CaptureInboxFailure.writeFailed)),
    );
    expect(await store.get(metadata.captureId), isNull);
    await database.execute('DROP TRIGGER reject_inbox_complete');
    final retry = await store.receive(
      metadata: metadata,
      authenticatedSourceId: 'source-1',
      body: Stream.error(StateError('completed final file should be reused')),
    );
    expect(retry.acknowledges(metadata), isTrue);
  });

  test('rejects path traversal found in persisted metadata', () async {
    final bytes = [3, 1, 4];
    final metadata = _metadata('capture-path', bytes);
    await store.receive(
      metadata: metadata,
      authenticatedSourceId: 'source-1',
      body: Stream.value(bytes),
    );
    await database.update(
      'capture_inbox',
      {'relative_path': '../outside.image'},
      where: 'capture_id = ?',
      whereArgs: [metadata.captureId.value],
    );
    await expectLater(
      store.get(metadata.captureId),
      throwsA(_failure(CaptureInboxFailure.invalidSource)),
    );
  });
}

Future<CaptureInboxStore> _openStore(
  Database database,
  Directory root, {
  DateTime Function()? clock,
}) => CaptureInboxStore.open(
  database: database,
  rootDirectory: root,
  limits: CaptureInboxLimits(maxPhotoBytes: 2 * 1024 * 1024),
  clock: clock,
);

CaptureMetadata _metadata(
  String id,
  List<int> bytes, {
  List<int>? hashBytes,
  String deviceId = 'untrusted-device-label',
}) => CaptureMetadata(
  captureId: CaptureId(id),
  deviceId: CaptureDeviceId(deviceId),
  sequence: 1,
  capturedAt: DateTime.utc(2026, 12, 22, 11),
  byteLength: bytes.length,
  mimeType: 'image/jpeg',
  sha256: sha256.convert(hashBytes ?? bytes).toString(),
);

Stream<List<int>> _chunks(List<int> bytes, int chunkSize) async* {
  for (var offset = 0; offset < bytes.length; offset += chunkSize) {
    final end = (offset + chunkSize < bytes.length)
        ? offset + chunkSize
        : bytes.length;
    yield bytes.sublist(offset, end);
  }
}

Stream<List<int>> _delayedChunks(List<int> bytes, Future<void> wait) async* {
  await wait;
  yield bytes;
}

Future<void> _waitForReservations(Database database, int count) async {
  final deadline = DateTime.now().add(const Duration(seconds: 3));
  while (DateTime.now().isBefore(deadline)) {
    final rows = await database.rawQuery(
      "SELECT COUNT(*) AS count FROM capture_inbox WHERE state = 'receiving'",
    );
    if ((rows.single['count'] as int) >= count) return;
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
  throw StateError('The expected inbox reservation was not created.');
}

Matcher _failure(CaptureInboxFailure failure) => isA<CaptureInboxException>()
    .having((error) => error.failure, 'failure', failure);
