import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:crypto/crypto.dart';
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';
import 'package:sqflite/sqflite.dart';

import '../application/capture_performance_diagnostics.dart';
import '../domain/capture_contracts.dart';

typedef CaptureIdentifierGenerator = String Function();
typedef CaptureSourceFileReader = Stream<List<int>> Function(File file);

class CaptureRecoveryIssue {
  const CaptureRecoveryIssue({
    required this.captureId,
    required this.failure,
    required this.message,
  });

  final CaptureId captureId;
  final CaptureStorageFailure failure;
  final String message;
}

class CaptureRecoveryReport {
  const CaptureRecoveryReport({
    required this.recoveredCaptureIds,
    required this.awaitingAuthorizationCaptureIds,
    required this.interruptedCaptureIds,
    required this.issues,
  });

  final List<CaptureId> recoveredCaptureIds;
  final List<CaptureId> awaitingAuthorizationCaptureIds;
  final List<CaptureId> interruptedCaptureIds;
  final List<CaptureRecoveryIssue> issues;
}

class CaptureOutboxStore implements CapturePhotoProfileStore {
  CaptureOutboxStore._({
    required this._database,
    required this._rootDirectory,
    required this._identifierGenerator,
    required this._sourceFileReader,
    required this._clock,
    required this._diagnostics,
  });

  final Database _database;
  final Directory _rootDirectory;
  final CaptureIdentifierGenerator _identifierGenerator;
  final CaptureSourceFileReader _sourceFileReader;
  final DateTime Function() _clock;
  final CapturePerformanceDiagnostics _diagnostics;
  Future<void> _mutationTail = Future<void>.value();
  late CaptureStorageLimits _limits;
  late CaptureRecoveryReport startupRecovery;

  Directory get _outboxDirectory =>
      Directory(path.join(_rootDirectory.path, 'outbox'));

  static Future<CaptureOutboxStore> open({
    required Database database,
    Directory? rootDirectory,
    CaptureStorageLimits? initialLimits,
    CaptureIdentifierGenerator? identifierGenerator,
    CaptureSourceFileReader? sourceFileReader,
    DateTime Function()? clock,
    CapturePerformanceDiagnostics? diagnostics,
  }) async {
    final root =
        rootDirectory ??
        Directory(
          path.join(
            (await getApplicationSupportDirectory()).path,
            'capture_media',
          ),
        );
    final store = CaptureOutboxStore._(
      database: database,
      rootDirectory: Directory(path.normalize(root.absolute.path)),
      identifierGenerator: identifierGenerator ?? _generateOpaqueIdentifier,
      sourceFileReader: sourceFileReader ?? (file) => file.openRead(),
      clock: clock ?? DateTime.now,
      diagnostics: diagnostics ?? CapturePerformanceDiagnostics.instance,
    );
    await store._initialize(initialLimits ?? CaptureStorageLimits());
    store.startupRecovery = await store.recover();
    return store;
  }

  Future<CaptureDeviceId> getOrCreateDeviceId() =>
      _serialize(_getOrCreateDeviceId);

  @override
  Future<CapturePhotoProfile> readPhotoProfile() async {
    final rows = await _database.query(
      'capture_camera_settings',
      columns: ['photo_profile'],
      where: 'singleton_id = ?',
      whereArgs: [1],
      limit: 1,
    );
    return CapturePhotoProfile.fromStorageValue(
      rows.isEmpty ? null : rows.single['photo_profile'] as String?,
    );
  }

  @override
  Future<void> writePhotoProfile(CapturePhotoProfile profile) =>
      _serialize(() async {
        await _database.update(
          'capture_camera_settings',
          {'photo_profile': profile.storageValue, 'updated_at': _timestamp},
          where: 'singleton_id = ?',
          whereArgs: [1],
        );
      });

  Future<CaptureMetadata> createMetadataForFile({
    required File file,
    required DateTime capturedAt,
    required String mimeType,
  }) => _serialize(() async {
    final metadataWatch = Stopwatch()..start();
    _validateMimeType(mimeType);
    final source = File(path.normalize(file.absolute.path));
    if (!await source.exists()) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'Il file sorgente non è disponibile.',
      );
    }
    final digestWatch = Stopwatch()..start();
    final digest = await _digestFile(source);
    final digestDuration = digestWatch.elapsed;
    if (digest.byteLength <= 0) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'Il file sorgente è vuoto.',
      );
    }
    if (digest.byteLength > _limits.maxPhotoBytes) {
      throw const CaptureStorageException(
        CaptureStorageFailure.photoTooLarge,
        'La fotografia supera il limite massimo configurato.',
      );
    }

    final sqliteWatch = Stopwatch()..start();
    final metadata = await _database.transaction((transaction) async {
      var identityRows = await transaction.query(
        'capture_device_identity',
        where: 'singleton_id = ?',
        whereArgs: [1],
        limit: 1,
      );
      if (identityRows.isEmpty) {
        await transaction.insert('capture_device_identity', {
          'singleton_id': 1,
          'device_id': _identifierGenerator(),
          'created_at': _timestamp,
          'next_sequence': 1,
        });
        identityRows = await transaction.query(
          'capture_device_identity',
          where: 'singleton_id = ?',
          whereArgs: [1],
          limit: 1,
        );
      }

      final identity = identityRows.single;
      final deviceId = CaptureDeviceId(identity['device_id']! as String);
      final sequence = identity['next_sequence']! as int;
      for (var attempt = 0; attempt < 8; attempt++) {
        final captureId = CaptureId(_identifierGenerator());
        final existing = await transaction.query(
          'capture_outbox',
          columns: ['capture_id'],
          where: 'capture_id = ?',
          whereArgs: [captureId.value],
          limit: 1,
        );
        if (existing.isNotEmpty) continue;

        await transaction.update(
          'capture_device_identity',
          {'next_sequence': sequence + 1},
          where: 'singleton_id = ?',
          whereArgs: [1],
        );
        return CaptureMetadata(
          captureId: captureId,
          deviceId: deviceId,
          sequence: sequence,
          capturedAt: capturedAt,
          byteLength: digest.byteLength,
          mimeType: mimeType,
          sha256: digest.sha256,
        );
      }
      throw StateError('Unable to allocate a unique capture identifier.');
    });
    _diagnostics.record(
      'client_sqlite_ms',
      sqliteWatch.elapsed,
      accumulate: true,
    );
    final metadataPrep =
        metadataWatch.elapsed - digestDuration - sqliteWatch.elapsed;
    _diagnostics.record('metadata_preparation_ms', metadataPrep);
    return metadata;
  });

  Future<CaptureStorageLimits> getStorageLimits() async {
    final rows = await _database.query(
      'capture_storage_settings',
      where: 'singleton_id = ?',
      whereArgs: [1],
      limit: 1,
    );
    if (rows.isEmpty) throw StateError('Capture storage settings are missing.');
    return _limitsFromRow(rows.single);
  }

  Future<void> updateStorageLimits(CaptureStorageLimits limits) =>
      _serialize(() async {
        final usedBytes = await _usedBytes();
        if (usedBytes > limits.quotaBytes) {
          throw const CaptureStorageException(
            CaptureStorageFailure.quotaExceeded,
            'La quota richiesta è inferiore allo spazio già occupato.',
          );
        }
        await _database.update(
          'capture_storage_settings',
          {
            'max_photo_bytes': limits.maxPhotoBytes,
            'quota_bytes': limits.quotaBytes,
          },
          where: 'singleton_id = ?',
          whereArgs: [1],
        );
        _limits = limits;
      });

  Future<int> get usedBytes => _usedBytes();

  Future<List<CaptureOutboxEntry>> pendingCaptures() async {
    final rows = await _database.query(
      'capture_outbox',
      where: 'state != ?',
      whereArgs: [CaptureOutboxStatus.received.name],
      orderBy: 'sequence',
    );
    return rows.map(_entryFromRow).toList(growable: false);
  }

  Future<CaptureOutboxEntry?> capture(CaptureId captureId) async {
    final rows = await _database.query(
      'capture_outbox',
      where: 'capture_id = ?',
      whereArgs: [captureId.value],
      limit: 1,
    );
    return rows.isEmpty ? null : _entryFromRow(rows.single);
  }

  Future<File?> originalFile(CaptureId captureId) async {
    final entry = await capture(captureId);
    final relativePath = entry?.relativePath;
    if (relativePath == null) return null;
    return _resolve(relativePath);
  }

  Future<File> verifiedOriginalFile(CaptureId captureId) async {
    final stored = await _requiredStoredCapture(captureId);
    final relativePath = stored.entry.relativePath;
    if (relativePath == null) {
      throw const CaptureStorageException(
        CaptureStorageFailure.integrityMismatch,
        'La fotografia non dispone di un file archiviato.',
      );
    }
    final file = _resolve(relativePath);
    if (!await _matches(file, stored.entry)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.integrityMismatch,
        'La fotografia archiviata non supera il controllo SHA-256.',
      );
    }
    return file;
  }

  Future<CaptureOutboxEntry> enqueueFile({
    required File sourceFile,
    required DateTime capturedAt,
    required String mimeType,
    CaptureSessionBinding? originBinding,
    CaptureId? captureId,
    CaptureMetadata? metadata,
  }) => _serialize(() async {
    _validateMimeType(mimeType);
    final source = File(path.normalize(sourceFile.absolute.path));
    if (path.isWithin(_rootDirectory.path, source.path)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'La sorgente deve trovarsi fuori dall’archivio immagini.',
      );
    }
    if (!await source.exists()) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'Il file sorgente non è disponibile.',
      );
    }

    final sourceLength = await _sourceLength(source);
    if (sourceLength <= 0) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'Il file sorgente è vuoto.',
      );
    }
    if (sourceLength > _limits.maxPhotoBytes) {
      throw const CaptureStorageException(
        CaptureStorageFailure.photoTooLarge,
        'La fotografia supera il limite massimo configurato.',
      );
    }

    final deviceId = await _getOrCreateDeviceId();
    if (metadata != null &&
        (metadata.deviceId != deviceId ||
            metadata.byteLength != sourceLength ||
            metadata.capturedAt != capturedAt.toUtc() ||
            metadata.mimeType != mimeType.toLowerCase() ||
            (captureId != null && captureId != metadata.captureId))) {
      throw const CaptureStorageException(
        CaptureStorageFailure.captureIdConflict,
        'I metadati dello scatto non corrispondono alla sorgente.',
      );
    }
    final existingId = metadata?.captureId ?? captureId;
    if (existingId != null) {
      final existing = await _storedCapture(existingId);
      if (existing != null) {
        if (metadata != null &&
            (existing.entry.deviceId != metadata.deviceId ||
                existing.entry.sequence != metadata.sequence ||
                existing.entry.sha256 != metadata.sha256)) {
          throw const CaptureStorageException(
            CaptureStorageFailure.captureIdConflict,
            'Il captureId esiste già con metadati differenti.',
          );
        }
        return _reuseCapture(
          existing,
          source,
          sourceLength,
          mimeType,
          originBinding,
        );
      }
    }

    // The streamed archive copy validates length and SHA-256 against metadata.
    // Direct store callers without prebuilt metadata need one source scan to
    // establish the expected digest before the streamed copy.
    final sourceDigest = metadata == null ? await _digestFile(source) : null;
    final stored = await _reserveCapture(
      requestedCaptureId: existingId,
      deviceId: deviceId,
      capturedAt: metadata?.capturedAt ?? capturedAt.toUtc(),
      byteLength: metadata?.byteLength ?? sourceLength,
      mimeType: metadata?.mimeType ?? mimeType.toLowerCase(),
      sha256: metadata?.sha256 ?? sourceDigest!.sha256,
      sourceFile: source,
      originBinding: originBinding,
      metadata: metadata,
    );
    return _writeAndFinalize(stored, source, _initialState(originBinding));
  });

  Future<void> authorizePendingCaptures({
    required CaptureDeviceId deviceId,
    required CaptureSessionBinding binding,
    required Iterable<CaptureId> captureIds,
  }) => _serialize(() async {
    final ids = captureIds.toList(growable: false);
    if (ids.isEmpty || ids.map((id) => id.value).toSet().length != ids.length) {
      throw const CaptureStorageException(
        CaptureStorageFailure.authorizationRequired,
        'Selezionare una sola volta almeno una fotografia da riprendere.',
      );
    }

    await _database.transaction((transaction) async {
      for (final captureId in ids) {
        final rows = await transaction.query(
          'capture_outbox',
          where: 'capture_id = ?',
          whereArgs: [captureId.value],
          limit: 1,
        );
        if (rows.isEmpty) {
          throw CaptureStorageException(
            CaptureStorageFailure.captureNotFound,
            'Fotografia ${captureId.value} non trovata.',
          );
        }
        final entry = _entryFromRow(rows.single);
        if (entry.deviceId != deviceId ||
            (entry.status != CaptureOutboxStatus.queued &&
                entry.status !=
                    CaptureOutboxStatus.awaitingExplicitAuthorization)) {
          throw CaptureStorageException(
            CaptureStorageFailure.authorizationRequired,
            'La fotografia ${captureId.value} non è autorizzabile in questa sessione.',
          );
        }
      }
      for (final captureId in ids) {
        final rows = await transaction.query(
          'capture_outbox',
          where: 'capture_id = ?',
          whereArgs: [captureId.value],
          limit: 1,
        );
        final entry = _entryFromRow(rows.single);
        final changes = <String, Object?>{
          'state': CaptureOutboxStatus.authorizedForSession.name,
          'resume_session_id': binding.sessionId,
          'resume_source_id': binding.sourceId,
          'updated_at': _timestamp,
        };
        if (entry.status == CaptureOutboxStatus.queued) {
          changes
            ..['origin_session_id'] = binding.sessionId
            ..['origin_source_id'] = binding.sourceId;
        }
        await transaction.update(
          'capture_outbox',
          changes,
          where: 'capture_id = ?',
          whereArgs: [captureId.value],
        );
      }
    });
  });

  Future<void> markAwaitingReceipt({
    required CaptureId captureId,
    required CaptureSessionBinding binding,
  }) => _serialize(() async {
    final sqliteWatch = Stopwatch()..start();
    final stored = await _requiredStoredCapture(captureId);
    if (stored.entry.status != CaptureOutboxStatus.authorizedForSession ||
        !_sameBinding(stored.entry.resumeBinding, binding)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.authorizationRequired,
        'La fotografia non è autorizzata per questa sessione.',
      );
    }
    await _database.update(
      'capture_outbox',
      {
        'state': CaptureOutboxStatus.awaitingReceipt.name,
        'updated_at': _timestamp,
      },
      where: 'capture_id = ?',
      whereArgs: [captureId.value],
    );
    _diagnostics.record(
      'client_sqlite_ms',
      sqliteWatch.elapsed,
      accumulate: true,
    );
  });

  Future<void> acknowledgeReceipt({
    required CaptureReceipt receipt,
    required CaptureSessionBinding binding,
  }) => _serialize(() async {
    final sqliteWatch = Stopwatch()..start();
    final stored = await _requiredStoredCapture(receipt.captureId);
    final entry = stored.entry;
    if (!receipt.acknowledges(entry.metadata)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidReceipt,
        'La ricevuta non corrisponde alla fotografia in coda.',
      );
    }
    if (entry.status != CaptureOutboxStatus.received &&
        (entry.status != CaptureOutboxStatus.awaitingReceipt ||
            !_sameBinding(entry.resumeBinding, binding))) {
      throw const CaptureStorageException(
        CaptureStorageFailure.authorizationRequired,
        'La ricevuta non appartiene alla sessione autorizzata.',
      );
    }
    if (entry.status != CaptureOutboxStatus.received) {
      await _database.update(
        'capture_outbox',
        {
          'state': CaptureOutboxStatus.received.name,
          'received_at': receipt.receivedAt.toIso8601String(),
          'updated_at': _timestamp,
        },
        where: 'capture_id = ?',
        whereArgs: [receipt.captureId.value],
      );
    }
    _diagnostics.record(
      'client_sqlite_ms',
      sqliteWatch.elapsed,
      accumulate: true,
    );
    await _deleteReceivedFiles(stored);
  });

  Future<CaptureRecoveryReport> recover() => _serialize(_recover);

  Future<void> _initialize(CaptureStorageLimits initialLimits) async {
    await _outboxDirectory.create(recursive: true);
    final rows = await _database.query(
      'capture_storage_settings',
      where: 'singleton_id = ?',
      whereArgs: [1],
      limit: 1,
    );
    if (rows.isEmpty) {
      await _database.insert('capture_storage_settings', {
        'singleton_id': 1,
        'max_photo_bytes': initialLimits.maxPhotoBytes,
        'quota_bytes': initialLimits.quotaBytes,
      });
      _limits = initialLimits;
      return;
    }
    _limits = _limitsFromRow(rows.single);
  }

  Future<CaptureDeviceId> _getOrCreateDeviceId() async {
    return _database.transaction((transaction) async {
      final rows = await transaction.query(
        'capture_device_identity',
        where: 'singleton_id = ?',
        whereArgs: [1],
        limit: 1,
      );
      if (rows.isNotEmpty) {
        return CaptureDeviceId(rows.single['device_id']! as String);
      }
      final id = CaptureDeviceId(_identifierGenerator());
      await transaction.insert('capture_device_identity', {
        'singleton_id': 1,
        'device_id': id.value,
        'created_at': _timestamp,
        'next_sequence': 1,
      });
      return id;
    });
  }

  Future<CaptureOutboxEntry> _reuseCapture(
    _StoredCapture stored,
    File source,
    int sourceLength,
    String mimeType,
    CaptureSessionBinding? originBinding,
  ) async {
    final entry = stored.entry;
    if (entry.byteLength != sourceLength ||
        entry.mimeType != mimeType.toLowerCase() ||
        (originBinding != null &&
            !_sameBinding(entry.originBinding, originBinding))) {
      throw const CaptureStorageException(
        CaptureStorageFailure.captureIdConflict,
        'Il captureId esiste già con metadati differenti.',
      );
    }
    final digest = await _digestFile(source);
    if (digest.sha256 != entry.sha256) {
      throw const CaptureStorageException(
        CaptureStorageFailure.captureIdConflict,
        'Il captureId esiste già con contenuto differente.',
      );
    }
    if (entry.status == CaptureOutboxStatus.received) return entry;
    final original = entry.relativePath == null
        ? null
        : _resolve(entry.relativePath!);
    if (original != null && await _matches(original, entry)) return entry;
    if (entry.status != CaptureOutboxStatus.interrupted &&
        entry.status != CaptureOutboxStatus.writing) {
      throw const CaptureStorageException(
        CaptureStorageFailure.integrityMismatch,
        'Il file in coda non corrisponde ai metadati registrati.',
      );
    }
    return _writeAndFinalize(
      stored,
      source,
      _initialState(entry.originBinding),
    );
  }

  Future<_StoredCapture> _reserveCapture({
    required CaptureId? requestedCaptureId,
    required CaptureDeviceId deviceId,
    required DateTime capturedAt,
    required int byteLength,
    required String mimeType,
    required String sha256,
    required File sourceFile,
    required CaptureSessionBinding? originBinding,
    required CaptureMetadata? metadata,
  }) async {
    final sqliteWatch = Stopwatch()..start();
    for (var attempt = 0; attempt < 8; attempt++) {
      final captureId = requestedCaptureId ?? CaptureId(_identifierGenerator());
      if (requestedCaptureId == null) {
        final existing = await _storedCapture(captureId);
        if (existing != null) continue;
      }

      final safeName = captureId.value;
      final relativePath = path.join('outbox', '$safeName.image');
      final stagingPath = path.join('outbox', '$safeName.part');
      await _database.transaction((transaction) async {
        final usageRows = await transaction.rawQuery(
          '''
          SELECT COALESCE(SUM(byte_length), 0) AS total_bytes
          FROM capture_outbox
          WHERE state != ? OR relative_path IS NOT NULL
        ''',
          [CaptureOutboxStatus.received.name],
        );
        final usedBytes = usageRows.single['total_bytes']! as int;
        if (byteLength > _limits.quotaBytes - usedBytes) {
          throw const CaptureStorageException(
            CaptureStorageFailure.quotaExceeded,
            'La quota immagini configurata ? esaurita.',
          );
        }
        final deviceRows = await transaction.query(
          'capture_device_identity',
          where: 'singleton_id = ?',
          whereArgs: [1],
          limit: 1,
        );
        final nextSequence = deviceRows.single['next_sequence']! as int;
        final sequence = metadata?.sequence ?? nextSequence;
        if (metadata != null) {
          if (metadata.deviceId != deviceId || sequence >= nextSequence) {
            throw const CaptureStorageException(
              CaptureStorageFailure.captureIdConflict,
              'La sequenza dello scatto non è stata riservata da questo dispositivo.',
            );
          }
          final sequenceRows = await transaction.query(
            'capture_outbox',
            columns: ['capture_id'],
            where: 'device_id = ? AND sequence = ?',
            whereArgs: [deviceId.value, sequence],
            limit: 1,
          );
          if (sequenceRows.isNotEmpty) {
            throw const CaptureStorageException(
              CaptureStorageFailure.captureIdConflict,
              'La sequenza dello scatto è già stata utilizzata.',
            );
          }
        } else {
          await transaction.update(
            'capture_device_identity',
            {'next_sequence': nextSequence + 1},
            where: 'singleton_id = ?',
            whereArgs: [1],
          );
        }
        await transaction.insert('capture_outbox', {
          'capture_id': captureId.value,
          'device_id': deviceId.value,
          'sequence': sequence,
          'captured_at': capturedAt.toIso8601String(),
          'mime_type': mimeType,
          'byte_length': byteLength,
          'sha256': sha256,
          'relative_path': relativePath,
          'staging_path': stagingPath,
          'source_path': sourceFile.path,
          'state': CaptureOutboxStatus.writing.name,
          'origin_session_id': originBinding?.sessionId,
          'origin_source_id': originBinding?.sourceId,
          'resume_session_id': originBinding?.sessionId,
          'resume_source_id': originBinding?.sourceId,
          'created_at': _timestamp,
          'updated_at': _timestamp,
        });
      });
      final result = await _requiredStoredCapture(captureId);
      _diagnostics.record(
        'client_sqlite_ms',
        sqliteWatch.elapsed,
        accumulate: true,
      );
      return result;
    }
    throw StateError('Unable to allocate a unique capture identifier.');
  }

  Future<CaptureOutboxEntry> _writeAndFinalize(
    _StoredCapture stored,
    File source,
    CaptureOutboxStatus finalState,
  ) async {
    final copyWatch = Stopwatch()..start();
    final entry = stored.entry;
    final relativePath = entry.relativePath;
    final stagingPath = stored.stagingPath;
    if (relativePath == null || stagingPath == null) {
      throw const CaptureStorageException(
        CaptureStorageFailure.writeFailed,
        'Percorsi temporanei della fotografia non disponibili.',
      );
    }
    final destination = _resolve(relativePath);
    if (await destination.exists()) {
      if (!await _matches(destination, entry)) {
        await _markInterrupted(entry.captureId);
        throw const CaptureStorageException(
          CaptureStorageFailure.integrityMismatch,
          'Il file finale esistente non supera la verifica di integrità.',
        );
      }
      return _finalizeExisting(stored, destination, finalState);
    }

    final staging = _resolve(stagingPath);
    RandomAccessFile? output;
    final digestSink = _CaptureDigestSink();
    final digestInput = sha256.startChunkedConversion(digestSink);
    _diagnostics.count('sha256_passes');
    var totalBytes = 0;
    try {
      output = await staging.open(mode: FileMode.write);
      await for (final chunk in _sourceFileReader(source)) {
        if (chunk.isEmpty) continue;
        totalBytes += chunk.length;
        if (totalBytes > entry.byteLength ||
            totalBytes > _limits.maxPhotoBytes) {
          throw const CaptureStorageException(
            CaptureStorageFailure.integrityMismatch,
            'La sorgente è cambiata durante la scrittura.',
          );
        }
        await output.writeFrom(chunk);
        if (_diagnostics.enabled) {
          final hashWatch = Stopwatch()..start();
          digestInput.add(chunk);
          _diagnostics.record(
            'client_sha256_ms',
            hashWatch.elapsed,
            accumulate: true,
          );
        } else {
          digestInput.add(chunk);
        }
      }
      digestInput.close();
      await output.flush();
      await output.close();
      output = null;
      if (totalBytes != entry.byteLength ||
          digestSink.value.toString() != entry.sha256) {
        throw const CaptureStorageException(
          CaptureStorageFailure.integrityMismatch,
          'La fotografia scritta non corrisponde ai metadati verificati.',
        );
      }
      _diagnostics.count('full_file_copies');
      await staging.rename(destination.path);
      await _database.update(
        'capture_outbox',
        {
          'state': finalState.name,
          'staging_path': null,
          'source_path': null,
          'updated_at': _timestamp,
        },
        where: 'capture_id = ?',
        whereArgs: [entry.captureId.value],
      );
      return (await _requiredStoredCapture(entry.captureId)).entry;
    } on FileSystemException catch (error) {
      await output?.close();
      await _markInterrupted(entry.captureId);
      throw CaptureStorageException(
        _isInsufficientSpace(error)
            ? CaptureStorageFailure.insufficientSpace
            : CaptureStorageFailure.writeFailed,
        _isInsufficientSpace(error)
            ? 'Spazio insufficiente per salvare la fotografia.'
            : 'Scrittura della fotografia non riuscita.',
        cause: error,
      );
    } catch (_) {
      await output?.close();
      await _markInterrupted(entry.captureId);
      rethrow;
    } finally {
      _diagnostics.record('local_copy_hash_ms', copyWatch.elapsed);
    }
  }

  Future<CaptureOutboxEntry> _finalizeExisting(
    _StoredCapture stored,
    File finalFile,
    CaptureOutboxStatus finalState,
  ) async {
    final entry = stored.entry;
    if (!await _matches(finalFile, entry)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.integrityMismatch,
        'Il file recuperato non supera la verifica di integrità.',
      );
    }
    final stagingPath = stored.stagingPath;
    if (stagingPath != null) {
      final staging = _resolve(stagingPath);
      if (await staging.exists()) await staging.delete();
    }
    await _database.update(
      'capture_outbox',
      {
        'state': finalState.name,
        'staging_path': null,
        'source_path': null,
        'updated_at': _timestamp,
      },
      where: 'capture_id = ?',
      whereArgs: [entry.captureId.value],
    );
    return (await _requiredStoredCapture(entry.captureId)).entry;
  }

  Future<CaptureRecoveryReport> _recover() async {
    final rows = await _database.query('capture_outbox', orderBy: 'sequence');
    final recovered = <CaptureId>[];
    final awaitingAuthorization = <CaptureId>[];
    final interrupted = <CaptureId>[];
    final issues = <CaptureRecoveryIssue>[];

    for (final row in rows) {
      var stored = _storedFromRow(row);
      var entry = stored.entry;
      if (entry.status == CaptureOutboxStatus.received) {
        try {
          await _deleteReceivedFiles(stored);
        } on FileSystemException catch (error) {
          issues.add(
            CaptureRecoveryIssue(
              captureId: entry.captureId,
              failure: CaptureStorageFailure.writeFailed,
              message: 'Pulizia della copia ricevuta non riuscita: $error',
            ),
          );
        }
        continue;
      }

      final isIncomplete =
          entry.status == CaptureOutboxStatus.writing ||
          entry.status == CaptureOutboxStatus.interrupted;
      final needsReauthorization =
          entry.originBinding != null &&
          (entry.status != CaptureOutboxStatus.awaitingExplicitAuthorization ||
              entry.resumeBinding != null);
      if (needsReauthorization) {
        await _database.update(
          'capture_outbox',
          {
            'state': isIncomplete
                ? entry.status.name
                : CaptureOutboxStatus.awaitingExplicitAuthorization.name,
            'resume_session_id': null,
            'resume_source_id': null,
            'updated_at': _timestamp,
          },
          where: 'capture_id = ?',
          whereArgs: [entry.captureId.value],
        );
        stored = (await _requiredStoredCapture(entry.captureId));
        entry = stored.entry;
      }

      if (entry.status == CaptureOutboxStatus.writing ||
          entry.status == CaptureOutboxStatus.interrupted) {
        try {
          final recoveredEntry = await _recoverInterrupted(stored);
          if (recoveredEntry.status ==
              CaptureOutboxStatus.awaitingExplicitAuthorization) {
            awaitingAuthorization.add(entry.captureId);
          } else {
            recovered.add(entry.captureId);
          }
        } on CaptureStorageException catch (error) {
          await _markInterrupted(entry.captureId);
          interrupted.add(entry.captureId);
          issues.add(
            CaptureRecoveryIssue(
              captureId: entry.captureId,
              failure: error.failure,
              message: error.message,
            ),
          );
        }
        continue;
      }

      if (entry.status == CaptureOutboxStatus.awaitingExplicitAuthorization) {
        awaitingAuthorization.add(entry.captureId);
      }
      final relativePath = entry.relativePath;
      if (relativePath == null ||
          !await _matches(_resolve(relativePath), entry)) {
        await _markInterrupted(entry.captureId);
        interrupted.add(entry.captureId);
        issues.add(
          CaptureRecoveryIssue(
            captureId: entry.captureId,
            failure: CaptureStorageFailure.integrityMismatch,
            message:
                'La fotografia in coda manca o non supera il controllo hash.',
          ),
        );
      }
    }
    return CaptureRecoveryReport(
      recoveredCaptureIds: List.unmodifiable(recovered),
      awaitingAuthorizationCaptureIds: List.unmodifiable(
        awaitingAuthorization.toSet().toList(),
      ),
      interruptedCaptureIds: List.unmodifiable(interrupted),
      issues: List.unmodifiable(issues),
    );
  }

  Future<CaptureOutboxEntry> _recoverInterrupted(_StoredCapture stored) async {
    final entry = stored.entry;
    final targetState = entry.originBinding == null
        ? CaptureOutboxStatus.queued
        : CaptureOutboxStatus.awaitingExplicitAuthorization;
    final relativePath = entry.relativePath;
    if (relativePath != null) {
      final finalFile = _resolve(relativePath);
      if (await finalFile.exists()) {
        return _finalizeExisting(stored, finalFile, targetState);
      }
    }

    final sourcePath = stored.sourcePath;
    if (sourcePath != null) {
      final source = File(sourcePath);
      if (await source.exists()) {
        final length = await _sourceLength(source);
        if (length != entry.byteLength ||
            (await _digestFile(source)).sha256 != entry.sha256) {
          throw const CaptureStorageException(
            CaptureStorageFailure.integrityMismatch,
            'La sorgente conservata non corrisponde alla fotografia originale.',
          );
        }
        return _writeAndFinalize(stored, source, targetState);
      }
    }

    final stagingPath = stored.stagingPath;
    if (stagingPath != null) {
      final staging = _resolve(stagingPath);
      if (await staging.exists() && await _matches(staging, entry)) {
        await staging.rename(_resolve(relativePath!).path);
        await _database.update(
          'capture_outbox',
          {
            'state': targetState.name,
            'staging_path': null,
            'source_path': null,
            'updated_at': _timestamp,
          },
          where: 'capture_id = ?',
          whereArgs: [entry.captureId.value],
        );
        return (await _requiredStoredCapture(entry.captureId)).entry;
      }
    }
    throw const CaptureStorageException(
      CaptureStorageFailure.invalidSource,
      'La scrittura è interrotta e la sorgente originale non è disponibile.',
    );
  }

  Future<void> _deleteReceivedFiles(_StoredCapture stored) async {
    final entry = stored.entry;
    final relativePath = entry.relativePath;
    if (relativePath != null) {
      final file = _resolve(relativePath);
      if (await file.exists()) await file.delete();
    }
    final stagingPath = stored.stagingPath;
    if (stagingPath != null) {
      final file = _resolve(stagingPath);
      if (await file.exists()) await file.delete();
    }
    await _database.update(
      'capture_outbox',
      {
        'relative_path': null,
        'staging_path': null,
        'source_path': null,
        'updated_at': _timestamp,
      },
      where: 'capture_id = ?',
      whereArgs: [entry.captureId.value],
    );
  }

  Future<_StoredCapture?> _storedCapture(CaptureId captureId) async {
    final rows = await _database.query(
      'capture_outbox',
      where: 'capture_id = ?',
      whereArgs: [captureId.value],
      limit: 1,
    );
    return rows.isEmpty ? null : _storedFromRow(rows.single);
  }

  Future<_StoredCapture> _requiredStoredCapture(CaptureId captureId) async {
    final stored = await _storedCapture(captureId);
    if (stored == null) {
      throw CaptureStorageException(
        CaptureStorageFailure.captureNotFound,
        'Fotografia ${captureId.value} non trovata.',
      );
    }
    return stored;
  }

  _StoredCapture _storedFromRow(Map<String, Object?> row) {
    return _StoredCapture(
      entry: _entryFromRow(row),
      stagingPath: row['staging_path'] as String?,
      sourcePath: row['source_path'] as String?,
    );
  }

  CaptureOutboxEntry _entryFromRow(Map<String, Object?> row) {
    final originSession = row['origin_session_id'] as String?;
    final originSource = row['origin_source_id'] as String?;
    final resumeSession = row['resume_session_id'] as String?;
    final resumeSource = row['resume_source_id'] as String?;
    return CaptureOutboxEntry(
      captureId: CaptureId(row['capture_id']! as String),
      deviceId: CaptureDeviceId(row['device_id']! as String),
      sequence: row['sequence']! as int,
      capturedAt: DateTime.parse(row['captured_at']! as String).toUtc(),
      byteLength: row['byte_length']! as int,
      mimeType: row['mime_type']! as String,
      sha256: row['sha256']! as String,
      relativePath: row['relative_path'] as String?,
      status: CaptureOutboxStatus.values.byName(row['state']! as String),
      originBinding: originSession == null || originSource == null
          ? null
          : CaptureSessionBinding(
              sessionId: originSession,
              sourceId: originSource,
            ),
      resumeBinding: resumeSession == null || resumeSource == null
          ? null
          : CaptureSessionBinding(
              sessionId: resumeSession,
              sourceId: resumeSource,
            ),
    );
  }

  CaptureStorageLimits _limitsFromRow(Map<String, Object?> row) =>
      CaptureStorageLimits(
        maxPhotoBytes: row['max_photo_bytes']! as int,
        quotaBytes: row['quota_bytes']! as int,
      );

  Future<int> _usedBytes() async {
    final sqliteWatch = Stopwatch()..start();
    final rows = await _database.rawQuery(
      '''
      SELECT COALESCE(SUM(byte_length), 0) AS total_bytes
      FROM capture_outbox
      WHERE state != ? OR relative_path IS NOT NULL
    ''',
      [CaptureOutboxStatus.received.name],
    );
    final total = rows.single['total_bytes']! as int;
    _diagnostics.record(
      'client_sqlite_ms',
      sqliteWatch.elapsed,
      accumulate: true,
    );
    return total;
  }

  Future<void> _markInterrupted(CaptureId captureId) async {
    await _database.update(
      'capture_outbox',
      {'state': CaptureOutboxStatus.interrupted.name, 'updated_at': _timestamp},
      where: 'capture_id = ? AND state != ?',
      whereArgs: [captureId.value, CaptureOutboxStatus.received.name],
    );
  }

  Future<bool> _matches(File file, CaptureOutboxEntry entry) async {
    if (!await file.exists()) return false;
    final length = await _sourceLength(file);
    if (length != entry.byteLength) return false;
    return (await _digestFile(file)).sha256 == entry.sha256;
  }

  Future<_FileDigest> _digestFile(File file) async {
    final digestWatch = Stopwatch()..start();
    final sink = _CaptureDigestSink();
    final input = sha256.startChunkedConversion(sink);
    var byteLength = 0;
    await for (final chunk in _sourceFileReader(file)) {
      if (chunk.isEmpty) continue;
      byteLength += chunk.length;
      input.add(chunk);
    }
    input.close();
    _diagnostics.count('sha256_passes');
    _diagnostics.record(
      'client_sha256_ms',
      digestWatch.elapsed,
      accumulate: true,
    );
    return _FileDigest(byteLength, sink.value.toString());
  }

  Future<int> _sourceLength(File source) async {
    try {
      return await source.length();
    } on FileSystemException catch (error) {
      throw CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'Impossibile leggere la fotografia sorgente.',
        cause: error,
      );
    }
  }

  File _resolve(String relativePath) {
    final resolved = path.normalize(
      path.join(_rootDirectory.path, relativePath),
    );
    if (!path.isWithin(_rootDirectory.path, resolved)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.writeFailed,
        'Percorso immagine non valido.',
      );
    }
    return File(resolved);
  }

  String get _timestamp => _clock().toUtc().toIso8601String();

  Future<T> _serialize<T>(Future<T> Function() action) {
    final previous = _mutationTail;
    final release = Completer<void>();
    _mutationTail = release.future;
    return () async {
      await previous;
      try {
        return await action();
      } finally {
        release.complete();
      }
    }();
  }

  static CaptureOutboxStatus _initialState(
    CaptureSessionBinding? originBinding,
  ) => originBinding == null
      ? CaptureOutboxStatus.queued
      : CaptureOutboxStatus.authorizedForSession;

  static bool _sameBinding(
    CaptureSessionBinding? left,
    CaptureSessionBinding right,
  ) => left?.sessionId == right.sessionId && left?.sourceId == right.sourceId;

  static void _validateMimeType(String mimeType) {
    if (!RegExp(
      r'^image/[a-zA-Z0-9.+-]+$',
      caseSensitive: false,
    ).hasMatch(mimeType)) {
      throw const CaptureStorageException(
        CaptureStorageFailure.invalidSource,
        'Formato MIME immagine non valido.',
      );
    }
  }

  static bool _isInsufficientSpace(FileSystemException error) {
    final errorCode = error.osError?.errorCode;
    final message = error.message.toLowerCase();
    return errorCode == 28 ||
        errorCode == 112 ||
        message.contains('no space left') ||
        message.contains('not enough space') ||
        message.contains('disk full');
  }
}

String _generateOpaqueIdentifier() {
  final bytes = List<int>.generate(16, (_) => Random.secure().nextInt(256));
  return base64Url.encode(bytes).replaceAll('=', '');
}

class _StoredCapture {
  const _StoredCapture({
    required this.entry,
    required this.stagingPath,
    required this.sourcePath,
  });

  final CaptureOutboxEntry entry;
  final String? stagingPath;
  final String? sourcePath;
}

class _FileDigest {
  const _FileDigest(this.byteLength, this.sha256);

  final int byteLength;
  final String sha256;
}

class _CaptureDigestSink implements Sink<Digest> {
  Digest? _value;

  Digest get value {
    final digest = _value;
    if (digest == null) throw StateError('Image digest was not finalized.');
    return digest;
  }

  @override
  void add(Digest data) {
    if (_value != null) throw StateError('Image digest was finalized twice.');
    _value = data;
  }

  @override
  void close() {}
}
