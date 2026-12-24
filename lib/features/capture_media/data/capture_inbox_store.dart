import 'dart:async';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';
import 'package:sqflite/sqflite.dart';

import '../application/capture_performance_diagnostics.dart';
import '../domain/capture_contracts.dart';
import 'capture_photo_file_probe.dart';

class CaptureInboxLimits {
  CaptureInboxLimits({
    this.maxPhotoBytes = 64 * 1024 * 1024,
    this.quotaBytes = 2 * 1024 * 1024 * 1024,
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

enum CaptureInboxFailure {
  invalidSource,
  photoTooLarge,
  quotaExceeded,
  integrityMismatch,
  captureIdConflict,
  captureNotFound,
  writeFailed,
  persistedFileUnavailable,
  receiveTimedOut,
}

class CaptureInboxException implements Exception {
  const CaptureInboxException(this.failure, this.message, {this.cause});

  final CaptureInboxFailure failure;
  final String message;
  final Object? cause;

  @override
  String toString() => message;
}

class CaptureInboxEntry {
  const CaptureInboxEntry({
    required this.metadata,
    required this.authenticatedSourceId,
    required this.receivedAt,
    required this.file,
  });

  final CaptureMetadata metadata;

  /// This value must come from the approved session grant, never from metadata.
  final String authenticatedSourceId;
  final DateTime receivedAt;
  final File file;
}

class CaptureInboxReceiveResult {
  const CaptureInboxReceiveResult({
    required this.receipt,
    required this.created,
  });

  final CaptureReceipt receipt;
  final bool created;
}

class CaptureInboxRecoveryReport {
  const CaptureInboxRecoveryReport({
    required this.recoveredCaptureIds,
    required this.removedIncompleteCaptureIds,
    required this.issues,
  });

  final List<CaptureId> recoveredCaptureIds;
  final List<CaptureId> removedIncompleteCaptureIds;
  final List<String> issues;
}

class CaptureInboxStore {
  CaptureInboxStore._({
    required this._database,
    required Directory rootDirectory,
    required this._limits,
    required this._clock,
  }) : _rootDirectory = Directory(path.normalize(rootDirectory.absolute.path));

  final Database _database;
  final Directory _rootDirectory;
  final DateTime Function() _clock;
  final CapturePerformanceDiagnostics _diagnostics =
      CapturePerformanceDiagnostics.instance;
  CaptureInboxLimits _limits;
  final Map<String, _ActiveReceive> _activeReceives = {};
  late CaptureInboxRecoveryReport startupRecovery;

  Directory get _stagingDirectory =>
      Directory(path.join(_rootDirectory.path, 'staging'));
  Directory get _photosDirectory =>
      Directory(path.join(_rootDirectory.path, 'photos'));

  static Future<CaptureInboxStore> open({
    required Database database,
    Directory? rootDirectory,
    CaptureInboxLimits? limits,
    DateTime Function()? clock,
  }) async {
    final root =
        rootDirectory ??
        Directory(
          path.join(
            (await getApplicationSupportDirectory()).path,
            'capture_media',
            'inbox',
          ),
        );
    final configuredLimits = limits ?? CaptureInboxLimits();
    final store = CaptureInboxStore._(
      database: database,
      rootDirectory: root,
      limits: configuredLimits,
      clock: clock ?? DateTime.now,
    );
    await store._stagingDirectory.create(recursive: true);
    await store._photosDirectory.create(recursive: true);
    await store._initializeSettings(configuredLimits);
    store.startupRecovery = await store.recover();
    await store._removeSourceBindingsWithoutReceipts();
    return store;
  }

  CaptureInboxLimits get limits => _limits;

  Future<void> updateLimits(CaptureInboxLimits limits) async {
    final used = await _usedBytes();
    if (used > limits.quotaBytes) {
      throw const CaptureInboxException(
        CaptureInboxFailure.quotaExceeded,
        'The requested inbox quota is below current usage.',
      );
    }
    await _database.update(
      'capture_inbox_settings',
      {
        'max_photo_bytes': limits.maxPhotoBytes,
        'quota_bytes': limits.quotaBytes,
      },
      where: 'singleton_id = ?',
      whereArgs: [1],
    );
    _limits = limits;
  }

  Future<int> get usedBytes => _usedBytes();

  Future<CaptureInboxEntry?> get(CaptureId captureId) async {
    final rows = await _database.query(
      'capture_inbox',
      where: 'capture_id = ? AND state = ?',
      whereArgs: [captureId.value, 'received'],
      limit: 1,
    );
    if (rows.isEmpty) return null;
    final row = rows.single;
    return _entryFromRow(row);
  }

  Future<List<CaptureInboxEntry>> entries() async {
    final rows = await _database.query(
      'capture_inbox',
      where: 'state = ?',
      whereArgs: ['received'],
      orderBy: 'received_at, capture_id',
    );
    return rows.map(_entryFromRow).toList(growable: false);
  }

  /// Receives bytes from a stream. `authenticatedSourceId` must be supplied by
  /// the caller from the approved session credential, not from photo metadata.
  Future<CaptureReceipt> receive({
    required CaptureMetadata metadata,
    required String authenticatedSourceId,
    required Stream<List<int>> body,
  }) => receiveWithOutcome(
    metadata: metadata,
    authenticatedSourceId: authenticatedSourceId,
    body: body,
  ).then((result) => result.receipt);

  Future<CaptureInboxReceiveResult> receiveWithOutcome({
    required CaptureMetadata metadata,
    required String authenticatedSourceId,
    required Stream<List<int>> body,
  }) async {
    final receiveWatch = Stopwatch()..start();
    _diagnostics.recordPhoto(bytes: metadata.byteLength);
    _validateSourceId(authenticatedSourceId);
    final active = _activeReceives[metadata.captureId.value];
    if (active != null) {
      if (!_sameIdentity(active, metadata, authenticatedSourceId)) {
        throw _conflict();
      }
      final result = await active.result;
      await _recordPhotoDimensions(metadata);
      _diagnostics.record('host_receive_persist_ms', receiveWatch.elapsed);
      _diagnostics.mark('host_persisted');
      return CaptureInboxReceiveResult(receipt: result.receipt, created: false);
    }

    final completer = Completer<CaptureInboxReceiveResult>();
    _activeReceives[metadata.captureId.value] = _ActiveReceive(
      metadata,
      authenticatedSourceId,
      completer.future,
    );
    try {
      final result = await _receiveOnce(
        metadata: metadata,
        authenticatedSourceId: authenticatedSourceId,
        body: body,
      );
      completer.complete(result);
      await _recordPhotoDimensions(metadata);
      _diagnostics.record('host_receive_persist_ms', receiveWatch.elapsed);
      _diagnostics.mark('host_persisted');
      return result;
    } on Object catch (error, stackTrace) {
      completer.completeError(error, stackTrace);
      // The owner handles the exception; suppress an unobserved completer error
      // when no simultaneous duplicate was awaiting this result.
      unawaited(completer.future.then<void>((_) {}, onError: (Object _) {}));
      Error.throwWithStackTrace(error, stackTrace);
    } finally {
      _activeReceives.remove(metadata.captureId.value);
    }
  }

  Future<CaptureInboxRecoveryReport> recover() async {
    final recovered = <CaptureId>[];
    final removed = <CaptureId>[];
    final issues = <String>[];
    final rows = await _database.query('capture_inbox');
    final referenced = <String>{};
    for (final row in rows) {
      final captureId = CaptureId(row['capture_id']! as String);
      final finalRelative = row['relative_path']! as String;
      referenced.add(finalRelative);
      final stagingRelative = row['staging_path'] as String?;
      if (stagingRelative != null) referenced.add(stagingRelative);
      final finalFile = _resolve(finalRelative);
      final state = row['state']! as String;
      if (state == 'received') {
        if (!await _matches(finalFile, row)) {
          issues.add('Received file missing or corrupt: ${captureId.value}');
        } else {
          try {
            await _ensureSourceBinding(row);
          } on CaptureInboxException catch (error) {
            issues.add(
              'Source binding conflict for ${captureId.value}: $error',
            );
          }
        }
        continue;
      }

      if (await _matches(finalFile, row)) {
        try {
          await _ensureSourceBinding(row);
        } on CaptureInboxException catch (error) {
          issues.add('Source binding conflict for ${captureId.value}: $error');
          continue;
        }
        final receivedAt = _clock().toUtc().toIso8601String();
        await _database.update(
          'capture_inbox',
          {
            'state': 'received',
            'staging_path': null,
            'received_at': receivedAt,
            'updated_at': receivedAt,
          },
          where: 'capture_id = ?',
          whereArgs: [captureId.value],
        );
        recovered.add(captureId);
        continue;
      }

      if (stagingRelative != null) {
        final staging = _resolve(stagingRelative);
        if (await _matches(staging, row)) {
          try {
            await _ensureSourceBinding(row);
          } on CaptureInboxException catch (error) {
            issues.add(
              'Source binding conflict for ${captureId.value}: $error',
            );
            continue;
          }
          await _photosDirectory.create(recursive: true);
          if (await finalFile.exists()) await finalFile.delete();
          await staging.rename(finalFile.path);
          final receivedAt = _clock().toUtc().toIso8601String();
          await _database.update(
            'capture_inbox',
            {
              'state': 'received',
              'staging_path': null,
              'received_at': receivedAt,
              'updated_at': receivedAt,
            },
            where: 'capture_id = ?',
            whereArgs: [captureId.value],
          );
          recovered.add(captureId);
          continue;
        }
        await _deleteIfExists(staging);
      }
      await _database.delete(
        'capture_inbox',
        where: 'capture_id = ? AND state = ?',
        whereArgs: [captureId.value, 'receiving'],
      );
      removed.add(captureId);
    }

    await _removeOrphanFiles(_stagingDirectory, referenced);
    await _removeOrphanFiles(_photosDirectory, referenced);
    return CaptureInboxRecoveryReport(
      recoveredCaptureIds: List.unmodifiable(recovered),
      removedIncompleteCaptureIds: List.unmodifiable(removed),
      issues: List.unmodifiable(issues),
    );
  }

  Future<CaptureInboxReceiveResult> _receiveOnce({
    required CaptureMetadata metadata,
    required String authenticatedSourceId,
    required Stream<List<int>> body,
  }) async {
    if (metadata.byteLength > _limits.maxPhotoBytes) {
      throw const CaptureInboxException(
        CaptureInboxFailure.photoTooLarge,
        'The image exceeds the configured maximum size.',
      );
    }

    var row = await _findRow(metadata.captureId);
    if (row != null) {
      _assertCompatible(row, metadata, authenticatedSourceId);
      if (row['state'] == 'received') {
        return CaptureInboxReceiveResult(
          receipt: await _verifiedExistingReceipt(row),
          created: false,
        );
      }
      final finalFile = _resolve(row['relative_path']! as String);
      if (await _matches(finalFile, row)) {
        await _ensureSourceBinding(row);
        return CaptureInboxReceiveResult(
          receipt: await _completeExisting(row, fileAlreadyVerified: true),
          created: true,
        );
      }
    }

    final stamp = _clock().toUtc().toIso8601String();
    final stagingRelative = path.join(
      'staging',
      '${metadata.captureId.value}.part',
    );
    final finalRelative = path.join(
      'photos',
      '${metadata.captureId.value}.image',
    );
    final reservationWatch = Stopwatch()..start();
    await _database.transaction((transaction) async {
      final existingRows = await transaction.query(
        'capture_inbox',
        where: 'capture_id = ?',
        whereArgs: [metadata.captureId.value],
        limit: 1,
      );
      if (existingRows.isNotEmpty) {
        final existing = existingRows.single;
        _assertCompatible(existing, metadata, authenticatedSourceId);
        if (existing['state'] == 'received') {
          return;
        }
        await transaction.update(
          'capture_inbox',
          {'staging_path': stagingRelative, 'updated_at': stamp},
          where: 'capture_id = ?',
          whereArgs: [metadata.captureId.value],
        );
        return;
      }

      final usageRows = await transaction.rawQuery('''
        SELECT COALESCE(SUM(byte_length), 0) AS used_bytes
        FROM capture_inbox WHERE state IN ('receiving', 'received')
      ''');
      final used = usageRows.single['used_bytes'] as int? ?? 0;
      if (metadata.byteLength > _limits.quotaBytes - used) {
        throw const CaptureInboxException(
          CaptureInboxFailure.quotaExceeded,
          'The capture inbox quota is exhausted.',
        );
      }
      await transaction.insert('capture_inbox', {
        'capture_id': metadata.captureId.value,
        'authenticated_source_id': authenticatedSourceId,
        'declared_device_id': metadata.deviceId.value,
        'sequence': metadata.sequence,
        'captured_at': metadata.capturedAt.toIso8601String(),
        'mime_type': metadata.mimeType,
        'byte_length': metadata.byteLength,
        'sha256': metadata.sha256,
        'relative_path': finalRelative,
        'staging_path': stagingRelative,
        'state': 'receiving',
        'received_at': null,
        'created_at': stamp,
        'updated_at': stamp,
      });
    });
    _diagnostics.record(
      'host_sqlite_ms',
      reservationWatch.elapsed,
      accumulate: true,
    );

    row = await _findRow(metadata.captureId);
    if (row == null) {
      throw const CaptureInboxException(
        CaptureInboxFailure.writeFailed,
        'The inbox reservation disappeared.',
      );
    }
    _assertCompatible(row, metadata, authenticatedSourceId);
    if (row['state'] == 'received') {
      return CaptureInboxReceiveResult(
        receipt: await _verifiedExistingReceipt(row),
        created: false,
      );
    }

    final staging = _resolve(row['staging_path']! as String);
    final finalFile = _resolve(row['relative_path']! as String);
    await staging.parent.create(recursive: true);
    RandomAccessFile? output;
    final digestSink = _DigestSink();
    final digestInput = sha256.startChunkedConversion(digestSink);
    final streamWatch = Stopwatch()..start();
    var totalBytes = 0;
    try {
      output = await staging.open(mode: FileMode.write);
      await for (final chunk in body) {
        totalBytes += chunk.length;
        if (totalBytes > metadata.byteLength ||
            totalBytes > _limits.maxPhotoBytes) {
          throw const CaptureInboxException(
            CaptureInboxFailure.integrityMismatch,
            'The streamed image exceeds its declared length.',
          );
        }
        if (_diagnostics.enabled) {
          final hashWatch = Stopwatch()..start();
          digestInput.add(chunk);
          _diagnostics.record(
            'host_sha256_ms',
            hashWatch.elapsed,
            accumulate: true,
          );
        } else {
          digestInput.add(chunk);
        }
        await output.writeFrom(chunk);
      }
      _diagnostics.record('host_stream_receive_ms', streamWatch.elapsed);
      final finalizeWatch = Stopwatch()..start();
      digestInput.close();
      _diagnostics.count('sha256_passes');
      await output.flush();
      await output.close();
      output = null;
      if (totalBytes != metadata.byteLength ||
          digestSink.value.toString() != metadata.sha256) {
        throw const CaptureInboxException(
          CaptureInboxFailure.integrityMismatch,
          'The streamed image does not match its declared size and SHA-256.',
        );
      }
      _diagnostics.count('full_file_copies');

      await _ensureSourceBinding(row);

      await finalFile.parent.create(recursive: true);
      if (await finalFile.exists()) {
        if (!await _matches(finalFile, row)) {
          throw const CaptureInboxException(
            CaptureInboxFailure.captureIdConflict,
            'A different file already occupies this capture ID.',
          );
        }
        await _deleteIfExists(staging);
      } else {
        await staging.rename(finalFile.path);
      }
      final receipt = await _completeExisting(row, fileAlreadyVerified: true);
      _diagnostics.record('host_finalize_ms', finalizeWatch.elapsed);
      return CaptureInboxReceiveResult(receipt: receipt, created: true);
    } on CaptureInboxException {
      rethrow;
    } on TimeoutException catch (error) {
      throw CaptureInboxException(
        CaptureInboxFailure.receiveTimedOut,
        'The image stream timed out before it was complete.',
        cause: error,
      );
    } on FileSystemException catch (error) {
      throw CaptureInboxException(
        CaptureInboxFailure.writeFailed,
        'The streamed image could not be persisted.',
        cause: error,
      );
    } on Object catch (error) {
      throw CaptureInboxException(
        CaptureInboxFailure.writeFailed,
        'The streamed image could not be read or persisted.',
        cause: error,
      );
    } finally {
      await output?.close();
    }
  }

  Future<CaptureReceipt> _completeExisting(
    Map<String, Object?> row, {
    bool fileAlreadyVerified = false,
  }) async {
    final captureId = CaptureId(row['capture_id']! as String);
    final file = _resolve(row['relative_path']! as String);
    if (!fileAlreadyVerified && !await _matches(file, row)) {
      throw const CaptureInboxException(
        CaptureInboxFailure.persistedFileUnavailable,
        'The persisted image is missing or corrupt.',
      );
    }
    final existingTime = row['received_at'] as String?;
    final receivedAt = existingTime ?? _clock().toUtc().toIso8601String();
    final sqliteWatch = Stopwatch()..start();
    await _database.transaction((transaction) async {
      await transaction.update(
        'capture_inbox',
        {
          'state': 'received',
          'staging_path': null,
          'received_at': receivedAt,
          'updated_at': receivedAt,
        },
        where: 'capture_id = ? AND state = ?',
        whereArgs: [captureId.value, 'receiving'],
      );
    });
    _diagnostics.record(
      'host_sqlite_ms',
      sqliteWatch.elapsed,
      accumulate: true,
    );
    return CaptureReceipt(
      captureId: captureId,
      sha256: row['sha256']! as String,
      receivedAt: DateTime.parse(receivedAt),
    );
  }

  Future<void> _recordPhotoDimensions(CaptureMetadata metadata) async {
    final stored = await get(metadata.captureId);
    final file = stored?.file;
    final dimensions = file == null ? null : await readJpegDimensions(file);
    _diagnostics.recordPhoto(
      bytes: metadata.byteLength,
      width: dimensions?.$1,
      height: dimensions?.$2,
    );
  }

  Future<CaptureReceipt> _verifiedExistingReceipt(
    Map<String, Object?> row,
  ) async {
    final file = _resolve(row['relative_path']! as String);
    if (!await _matches(file, row)) {
      throw const CaptureInboxException(
        CaptureInboxFailure.persistedFileUnavailable,
        'The persisted image is missing or corrupt; no receipt was returned.',
      );
    }
    await _ensureSourceBinding(row);
    return CaptureReceipt(
      captureId: CaptureId(row['capture_id']! as String),
      sha256: row['sha256']! as String,
      receivedAt: DateTime.parse(row['received_at']! as String),
    );
  }

  Future<void> _ensureSourceBinding(Map<String, Object?> row) async {
    final sourceId = row['authenticated_source_id']! as String;
    final deviceId = row['declared_device_id']! as String;
    final sqliteWatch = Stopwatch()..start();
    await _database.transaction((transaction) async {
      final existing = await transaction.query(
        'capture_source_identity',
        where: 'authenticated_source_id = ?',
        whereArgs: [sourceId],
        limit: 1,
      );
      if (existing.isNotEmpty) {
        if (existing.single['device_id'] != deviceId) throw _conflict();
        return;
      }
      await transaction.insert('capture_source_identity', {
        'authenticated_source_id': sourceId,
        'device_id': deviceId,
        'bound_at': _clock().toUtc().toIso8601String(),
      });
    });
    _diagnostics.record(
      'host_sqlite_ms',
      sqliteWatch.elapsed,
      accumulate: true,
    );
  }

  Future<void> _removeSourceBindingsWithoutReceipts() async {
    final bindings = await _database.query('capture_source_identity');
    for (final binding in bindings) {
      final sourceId = binding['authenticated_source_id']! as String;
      final receivedRows = await _database.query(
        'capture_inbox',
        columns: ['capture_id'],
        where: 'authenticated_source_id = ? AND state = ?',
        whereArgs: [sourceId, 'received'],
        limit: 1,
      );
      if (receivedRows.isEmpty) {
        await _database.delete(
          'capture_source_identity',
          where: 'authenticated_source_id = ?',
          whereArgs: [sourceId],
        );
      }
    }
  }

  Future<Map<String, Object?>?> _findRow(CaptureId captureId) async {
    final rows = await _database.query(
      'capture_inbox',
      where: 'capture_id = ?',
      whereArgs: [captureId.value],
      limit: 1,
    );
    return rows.isEmpty ? null : rows.single;
  }

  CaptureInboxEntry _entryFromRow(Map<String, Object?> row) =>
      CaptureInboxEntry(
        metadata: CaptureMetadata(
          captureId: CaptureId(row['capture_id']! as String),
          deviceId: CaptureDeviceId(row['declared_device_id']! as String),
          sequence: row['sequence']! as int,
          capturedAt: DateTime.parse(row['captured_at']! as String),
          byteLength: row['byte_length']! as int,
          mimeType: row['mime_type']! as String,
          sha256: row['sha256']! as String,
        ),
        authenticatedSourceId: row['authenticated_source_id']! as String,
        receivedAt: DateTime.parse(row['received_at']! as String),
        file: _resolve(row['relative_path']! as String),
      );

  void _assertCompatible(
    Map<String, Object?> row,
    CaptureMetadata metadata,
    String authenticatedSourceId,
  ) {
    final compatible =
        row['capture_id'] == metadata.captureId.value &&
        row['authenticated_source_id'] == authenticatedSourceId &&
        row['declared_device_id'] == metadata.deviceId.value &&
        row['sequence'] == metadata.sequence &&
        row['captured_at'] == metadata.capturedAt.toIso8601String() &&
        row['mime_type'] == metadata.mimeType &&
        row['byte_length'] == metadata.byteLength &&
        row['sha256'] == metadata.sha256;
    if (!compatible) throw _conflict();
  }

  bool _sameIdentity(
    _ActiveReceive active,
    CaptureMetadata metadata,
    String authenticatedSourceId,
  ) =>
      active.authenticatedSourceId == authenticatedSourceId &&
      active.metadata.captureId == metadata.captureId &&
      active.metadata.deviceId == metadata.deviceId &&
      active.metadata.sequence == metadata.sequence &&
      active.metadata.capturedAt == metadata.capturedAt &&
      active.metadata.mimeType == metadata.mimeType &&
      active.metadata.byteLength == metadata.byteLength &&
      active.metadata.sha256 == metadata.sha256;

  CaptureInboxException _conflict() => const CaptureInboxException(
    CaptureInboxFailure.captureIdConflict,
    'The capture ID already belongs to incompatible metadata or source identity.',
  );

  Future<bool> _matches(File file, Map<String, Object?> row) async {
    if (!await file.exists()) return false;
    final expectedLength = row['byte_length']! as int;
    final expectedHash = row['sha256']! as String;
    try {
      final stat = await file.stat();
      if (stat.type != FileSystemEntityType.file ||
          stat.size != expectedLength) {
        return false;
      }
      final digest = await _digestFile(file);
      return digest.$1 == expectedLength && digest.$2 == expectedHash;
    } on FileSystemException {
      return false;
    }
  }

  Future<(int, String)> _digestFile(File file) async {
    final digestWatch = Stopwatch()..start();
    final sink = _DigestSink();
    final input = sha256.startChunkedConversion(sink);
    var length = 0;
    await for (final chunk in file.openRead()) {
      length += chunk.length;
      input.add(chunk);
    }
    input.close();
    _diagnostics.count('sha256_passes');
    _diagnostics.record(
      'host_sha256_ms',
      digestWatch.elapsed,
      accumulate: true,
    );
    return (length, sink.value.toString());
  }

  Future<int> _usedBytes() async {
    final rows = await _database.rawQuery('''
      SELECT COALESCE(SUM(byte_length), 0) AS used_bytes
      FROM capture_inbox WHERE state IN ('receiving', 'received')
    ''');
    return rows.single['used_bytes'] as int? ?? 0;
  }

  Future<void> _initializeSettings(CaptureInboxLimits initial) async {
    final rows = await _database.query(
      'capture_inbox_settings',
      where: 'singleton_id = ?',
      whereArgs: [1],
      limit: 1,
    );
    if (rows.isEmpty) {
      await _database.insert('capture_inbox_settings', {
        'singleton_id': 1,
        'max_photo_bytes': initial.maxPhotoBytes,
        'quota_bytes': initial.quotaBytes,
      });
    } else {
      _limits = CaptureInboxLimits(
        maxPhotoBytes: rows.single['max_photo_bytes']! as int,
        quotaBytes: rows.single['quota_bytes']! as int,
      );
    }
  }

  Future<void> _removeOrphanFiles(
    Directory directory,
    Set<String> referenced,
  ) async {
    if (!await directory.exists()) return;
    await for (final entity in directory.list(followLinks: false)) {
      if (entity is! File) continue;
      final relative = path.relative(entity.path, from: _rootDirectory.path);
      if (!referenced.contains(relative)) await _deleteIfExists(entity);
    }
  }

  Future<void> _deleteIfExists(File file) async {
    if (await file.exists()) await file.delete();
  }

  File _resolve(String relativePath) {
    final normalized = path.normalize(relativePath);
    final segments = path.split(normalized);
    if (path.isAbsolute(relativePath) ||
        normalized != relativePath ||
        normalized == '.' ||
        segments.length != 2 ||
        !const {'staging', 'photos'}.contains(segments.first) ||
        segments.last == '..' ||
        segments.last == '.') {
      throw const CaptureInboxException(
        CaptureInboxFailure.invalidSource,
        'Invalid inbox relative path.',
      );
    }
    final target = path.normalize(path.join(_rootDirectory.path, normalized));
    if (!path.isWithin(_rootDirectory.path, target)) {
      throw const CaptureInboxException(
        CaptureInboxFailure.invalidSource,
        'Inbox path escapes its storage directory.',
      );
    }
    return File(target);
  }

  void _validateSourceId(String sourceId) {
    if (!RegExp(r'^[A-Za-z0-9._~-]{1,128}$').hasMatch(sourceId)) {
      throw const CaptureInboxException(
        CaptureInboxFailure.invalidSource,
        'Invalid authenticated source identifier.',
      );
    }
  }
}

class _ActiveReceive {
  const _ActiveReceive(this.metadata, this.authenticatedSourceId, this.result);

  final CaptureMetadata metadata;
  final String authenticatedSourceId;
  final Future<CaptureInboxReceiveResult> result;
}

class _DigestSink implements Sink<Digest> {
  Digest? _digest;

  Digest get value {
    final digest = _digest;
    if (digest == null) throw StateError('The SHA-256 stream is incomplete.');
    return digest;
  }

  @override
  void add(Digest data) {
    if (_digest != null) throw StateError('The SHA-256 stream was finalized.');
    _digest = data;
  }

  @override
  void close() {}
}
