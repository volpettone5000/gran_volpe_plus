import 'dart:convert';

import 'package:path/path.dart' as path;
import 'package:sqflite/sqflite.dart';

class RaceDatabase {
  static const databaseName = 'gran_volpe_plus.db';
  static const schemaVersion = 9;

  Future<Database> open({String? databasePath}) async {
    final resolvedPath =
        databasePath ?? path.join(await getDatabasesPath(), databaseName);
    return openDatabase(
      resolvedPath,
      version: schemaVersion,
      onConfigure: _configure,
      onCreate: _createSchema,
      onUpgrade: _upgradeSchema,
      onOpen: _verifyForeignKeys,
    );
  }

  Future<void> _configure(Database database) async {
    final currentVersion =
        Sqflite.firstIntValue(await database.rawQuery('PRAGMA user_version')) ??
        0;
    await database.execute(
      currentVersion == 1
          ? 'PRAGMA foreign_keys = OFF'
          : 'PRAGMA foreign_keys = ON',
    );
  }

  Future<void> _createSchema(Database database, int version) async {
    await _createRaceTable(database);
    await _createAthleteTable(database);
    await _createParticipationTable(database, 'race_athletes');
    await _createPassagesTable(database, 'race_passages', 'race_athletes');
    await _createPassageCorrectionsTable(database);
    await _createPassageAttributionCorrectionsTable(database);
    await _createCaptureStorageTables(database);
    await _createCaptureInboxTables(database);
    await _createCaptureSourceIdentityTable(database);
    await _createCaptureCameraSettingsTable(database);
    await _createIndexes(database);
  }

  Future<void> _upgradeSchema(
    Database database,
    int oldVersion,
    int newVersion,
  ) async {
    if (oldVersion < 2) {
      await _migrateV1ToV2(database);
    }
    if (oldVersion < 3) {
      await _migrateV2ToV3(database);
    }
    if (oldVersion < 4) {
      await _migrateV3ToV4(database);
    }
    if (oldVersion < 5) {
      await _migrateV4ToV5(database);
    }
    if (oldVersion < 6) {
      await _migrateV5ToV6(database);
    }
    if (oldVersion < 7) {
      await _migrateV6ToV7(database);
    }
    if (oldVersion < 8) {
      await _migrateV7ToV8(database);
    }
    if (oldVersion < 9) {
      await _createCaptureCameraSettingsTable(database);
    }
  }

  Future<void> _migrateV5ToV6(Database database) async {
    await _createCaptureStorageTables(database);
  }

  Future<void> _migrateV6ToV7(Database database) async {
    await _createCaptureInboxTables(database);
  }

  Future<void> _migrateV7ToV8(Database database) async {
    await _createCaptureSourceIdentityTable(database);
    await database.execute('''
      INSERT INTO capture_source_identity (
        authenticated_source_id,
        device_id,
        bound_at
      )
      SELECT authenticated_source_id, MIN(declared_device_id), MIN(created_at)
      FROM capture_inbox
      GROUP BY authenticated_source_id
      HAVING COUNT(DISTINCT declared_device_id) = 1
    ''');
  }

  Future<void> _createCaptureCameraSettingsTable(Database database) async {
    await database.execute('''
      CREATE TABLE capture_camera_settings (
        singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
        photo_profile TEXT NOT NULL DEFAULT 'standard'
          CHECK (photo_profile IN ('economy', 'standard', 'high_quality')),
        updated_at TEXT NOT NULL
      )
    ''');
    await database.insert('capture_camera_settings', {
      'singleton_id': 1,
      'photo_profile': 'standard',
      'updated_at': DateTime.now().toUtc().toIso8601String(),
    });
  }

  Future<void> _migrateV4ToV5(Database database) async {
    await _createPassageAttributionCorrectionsTable(database);
  }

  Future<void> _migrateV3ToV4(Database database) async {
    await database.execute('ALTER TABLE races ADD COLUMN started_at TEXT');
    await database.execute('ALTER TABLE races ADD COLUMN finished_at TEXT');
    await database.execute('''
      ALTER TABLE race_passages ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'
    ''');
    await database.execute(
      'ALTER TABLE race_passages ADD COLUMN corrected_recorded_at TEXT',
    );
    await database.execute(
      'ALTER TABLE race_passages ADD COLUMN corrected_at TEXT',
    );
    await database.execute(
      'ALTER TABLE race_passages ADD COLUMN cancelled_at TEXT',
    );
    await database.execute(
      'ALTER TABLE race_passages ADD COLUMN cancellation_reason TEXT',
    );
    await _createPassageCorrectionsTable(database);
  }

  Future<void> _migrateV2ToV3(Database database) async {
    await database.execute('''
      ALTER TABLE athletes ADD COLUMN birth_year INTEGER
        CHECK (birth_year IS NULL OR birth_year BETWEEN 1000 AND 9999)
    ''');
    await database.execute('ALTER TABLE athletes ADD COLUMN team TEXT');
  }

  Future<void> _migrateV1ToV2(Database database) async {
    final racesBefore = await _snapshot(database, 'races', const [
      'id',
      'name',
      'race_date',
      'type',
      'distance_km',
      'mode',
      'duration_hours',
      'capture_mode',
      'status',
      'created_at',
    ]);
    final athletesBefore = await _snapshot(database, 'athletes', const [
      'id',
      'first_name',
      'last_name',
      'created_at',
    ]);
    final participantsBefore = await _snapshot(
      database,
      'race_athletes',
      const ['id', 'race_id', 'athlete_id', 'bib_number', 'assigned_at'],
    );
    final passagesBefore = await _snapshot(database, 'race_passages', const [
      'id',
      'race_athlete_id',
      'passage_number',
      'recorded_at',
    ]);

    await database.execute('ALTER TABLE athletes ADD COLUMN archived_at TEXT');
    await _createParticipationTable(database, 'race_athletes_v2');
    await _createPassagesTable(
      database,
      'race_passages_v2',
      'race_athletes_v2',
      includeTimingFields: false,
    );
    await database.execute('''
      INSERT INTO race_athletes_v2 (
        id, race_id, athlete_id, bib_number, assigned_at, status
      )
      SELECT id, race_id, athlete_id, bib_number, assigned_at, 'registered'
      FROM race_athletes
    ''');
    await database.execute('''
      INSERT INTO race_passages_v2 (
        id, race_athlete_id, passage_number, recorded_at
      )
      SELECT id, race_athlete_id, passage_number, recorded_at
      FROM race_passages
    ''');

    await _verifySnapshot(database, 'races', const [
      'id',
      'name',
      'race_date',
      'type',
      'distance_km',
      'mode',
      'duration_hours',
      'capture_mode',
      'status',
      'created_at',
    ], racesBefore);
    await _verifySnapshot(database, 'athletes', const [
      'id',
      'first_name',
      'last_name',
      'created_at',
    ], athletesBefore);
    await _verifySnapshot(database, 'race_athletes_v2', const [
      'id',
      'race_id',
      'athlete_id',
      'bib_number',
      'assigned_at',
    ], participantsBefore);
    await _verifySnapshot(database, 'race_passages_v2', const [
      'id',
      'race_athlete_id',
      'passage_number',
      'recorded_at',
    ], passagesBefore);

    await database.execute('DROP TABLE race_passages');
    await database.execute('DROP TABLE race_athletes');
    await database.execute(
      'ALTER TABLE race_athletes_v2 RENAME TO race_athletes',
    );
    await database.execute(
      'ALTER TABLE race_passages_v2 RENAME TO race_passages',
    );
    await _createIndexes(database);
  }

  Future<String> _snapshot(
    Database database,
    String table,
    List<String> columns,
  ) async {
    final rows = await database.query(table, columns: columns, orderBy: 'id');
    return jsonEncode(
      rows.map((row) => columns.map((column) => row[column]).toList()).toList(),
    );
  }

  Future<void> _verifySnapshot(
    Database database,
    String table,
    List<String> columns,
    String expected,
  ) async {
    final actual = await _snapshot(database, table, columns);
    if (actual != expected) {
      throw StateError('SQLite migration changed existing rows in $table.');
    }
  }

  Future<void> _verifyForeignKeys(Database database) async {
    await database.execute('PRAGMA foreign_keys = ON');
    final violations = await database.rawQuery('PRAGMA foreign_key_check');
    if (violations.isNotEmpty) {
      throw StateError(
        'SQLite foreign key validation failed: ${jsonEncode(violations)}',
      );
    }
  }

  Future<void> _createRaceTable(Database database) async {
    await database.execute('''
      CREATE TABLE races (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        race_date TEXT,
        type TEXT NOT NULL CHECK (type IN ('singleLap', 'circuit')),
        distance_km REAL NOT NULL CHECK (distance_km > 0),
        mode TEXT NOT NULL CHECK (mode IN ('distance', 'duration')),
        duration_hours INTEGER,
        capture_mode TEXT NOT NULL CHECK (
          capture_mode IN (
            'smartphoneMainCamera',
            'secondSmartphoneWifi',
            'externalWifiCamera'
          )
        ),
        status TEXT NOT NULL CHECK (
          status IN ('notStarted', 'running', 'finished', 'cancelled')
        ),
        created_at TEXT NOT NULL,
        started_at TEXT,
        finished_at TEXT,
        CHECK (
          (mode = 'distance' AND duration_hours IS NULL) OR
          (mode = 'duration' AND duration_hours > 0)
        )
      )
    ''');
  }

  Future<void> _createAthleteTable(Database database) async {
    await database.execute('''
      CREATE TABLE athletes (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        first_name TEXT NOT NULL,
        last_name TEXT NOT NULL,
        created_at TEXT NOT NULL,
        archived_at TEXT,
        birth_year INTEGER
          CHECK (birth_year IS NULL OR birth_year BETWEEN 1000 AND 9999),
        team TEXT
      )
    ''');
  }

  Future<void> _createParticipationTable(
    Database database,
    String tableName,
  ) async {
    await database.execute('''
      CREATE TABLE $tableName (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        race_id INTEGER NOT NULL REFERENCES races(id) ON DELETE CASCADE,
        athlete_id INTEGER NOT NULL REFERENCES athletes(id) ON DELETE RESTRICT,
        bib_number TEXT NOT NULL,
        assigned_at TEXT NOT NULL,
        status TEXT NOT NULL DEFAULT 'registered'
          CHECK (status IN ('registered', 'withdrawn'))
      )
    ''');
  }

  Future<void> _createPassagesTable(
    Database database,
    String tableName,
    String participantTable, {
    bool includeTimingFields = true,
  }) async {
    final timingFields = includeTimingFields
        ? '''
        source TEXT NOT NULL DEFAULT 'manual',
        corrected_recorded_at TEXT,
        corrected_at TEXT,
        cancelled_at TEXT,
        cancellation_reason TEXT,
        '''
        : '';
    await database.execute('''
      CREATE TABLE $tableName (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        race_athlete_id INTEGER NOT NULL
          REFERENCES $participantTable(id) ON DELETE CASCADE,
        passage_number INTEGER NOT NULL CHECK (passage_number > 0),
        recorded_at TEXT NOT NULL,
        $timingFields
        UNIQUE (race_athlete_id, passage_number)
      )
    ''');
  }

  Future<void> _createPassageCorrectionsTable(Database database) async {
    await database.execute('''
      CREATE TABLE race_passage_corrections (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        race_passage_id INTEGER NOT NULL
          REFERENCES race_passages(id) ON DELETE CASCADE,
        previous_recorded_at TEXT NOT NULL,
        corrected_recorded_at TEXT NOT NULL,
        corrected_at TEXT NOT NULL,
        reason TEXT
      )
    ''');
    await database.execute('''
      CREATE INDEX race_passage_corrections_passage
      ON race_passage_corrections(race_passage_id, corrected_at)
    ''');
  }

  Future<void> _createPassageAttributionCorrectionsTable(
    Database database,
  ) async {
    await database.execute('''
      CREATE TABLE race_passage_attribution_corrections (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        race_passage_id INTEGER NOT NULL
          REFERENCES race_passages(id) ON DELETE CASCADE,
        previous_race_athlete_id INTEGER NOT NULL,
        new_race_athlete_id INTEGER NOT NULL,
        previous_athlete_id INTEGER NOT NULL,
        new_athlete_id INTEGER NOT NULL,
        previous_athlete_name TEXT NOT NULL,
        new_athlete_name TEXT NOT NULL,
        previous_bib_number TEXT NOT NULL,
        new_bib_number TEXT NOT NULL,
        previous_passage_number INTEGER NOT NULL,
        new_passage_number INTEGER NOT NULL,
        corrected_at TEXT NOT NULL
      )
    ''');
    await database.execute('''
      CREATE INDEX race_passage_attribution_corrections_passage
      ON race_passage_attribution_corrections(race_passage_id, corrected_at, id)
    ''');
  }

  Future<void> _createCaptureStorageTables(Database database) async {
    await database.execute('''
      CREATE TABLE capture_device_identity (
        singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
        device_id TEXT NOT NULL UNIQUE,
        created_at TEXT NOT NULL,
        next_sequence INTEGER NOT NULL DEFAULT 1 CHECK (next_sequence > 0)
      )
    ''');
    await database.execute('''
      CREATE TABLE capture_storage_settings (
        singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
        max_photo_bytes INTEGER NOT NULL CHECK (max_photo_bytes > 0),
        quota_bytes INTEGER NOT NULL CHECK (quota_bytes >= max_photo_bytes)
      )
    ''');
    await database.execute('''
      CREATE TABLE capture_outbox (
        capture_id TEXT PRIMARY KEY NOT NULL,
        device_id TEXT NOT NULL
          REFERENCES capture_device_identity(device_id) ON DELETE RESTRICT,
        sequence INTEGER NOT NULL CHECK (sequence > 0),
        captured_at TEXT NOT NULL,
        mime_type TEXT NOT NULL,
        byte_length INTEGER NOT NULL CHECK (byte_length > 0),
        sha256 TEXT NOT NULL CHECK (length(sha256) = 64),
        relative_path TEXT UNIQUE,
        staging_path TEXT UNIQUE,
        source_path TEXT,
        state TEXT NOT NULL CHECK (
          state IN (
            'writing',
            'queued',
            'interrupted',
            'awaitingExplicitAuthorization',
            'authorizedForSession',
            'awaitingReceipt',
            'received'
          )
        ),
        origin_session_id TEXT,
        origin_source_id TEXT,
        resume_session_id TEXT,
        resume_source_id TEXT,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL,
        received_at TEXT,
        UNIQUE (device_id, sequence),
        CHECK (
          (origin_session_id IS NULL AND origin_source_id IS NULL) OR
          (origin_session_id IS NOT NULL AND origin_source_id IS NOT NULL)
        ),
        CHECK (
          (resume_session_id IS NULL AND resume_source_id IS NULL) OR
          (resume_session_id IS NOT NULL AND resume_source_id IS NOT NULL)
        ),
        CHECK (state = 'received' OR relative_path IS NOT NULL),
        CHECK (
          state IN ('writing', 'interrupted') OR staging_path IS NULL
        ),
        CHECK (state IN ('writing', 'interrupted') OR source_path IS NULL),
        CHECK (state != 'received' OR received_at IS NOT NULL)
      )
    ''');
    await database.execute('''
      CREATE INDEX capture_outbox_state_sequence
      ON capture_outbox(state, sequence)
    ''');
  }

  Future<void> _createCaptureInboxTables(Database database) async {
    await database.execute('''
      CREATE TABLE capture_inbox_settings (
        singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
        max_photo_bytes INTEGER NOT NULL CHECK (max_photo_bytes > 0),
        quota_bytes INTEGER NOT NULL CHECK (quota_bytes >= max_photo_bytes)
      )
    ''');
    await database.execute('''
      CREATE TABLE capture_inbox (
        capture_id TEXT PRIMARY KEY NOT NULL,
        authenticated_source_id TEXT NOT NULL,
        declared_device_id TEXT NOT NULL,
        sequence INTEGER NOT NULL CHECK (sequence > 0),
        captured_at TEXT NOT NULL,
        mime_type TEXT NOT NULL,
        byte_length INTEGER NOT NULL CHECK (byte_length > 0),
        sha256 TEXT NOT NULL CHECK (length(sha256) = 64),
        relative_path TEXT NOT NULL UNIQUE,
        staging_path TEXT UNIQUE,
        state TEXT NOT NULL CHECK (state IN ('receiving', 'received')),
        received_at TEXT,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL,
        CHECK (
          (state = 'receiving' AND received_at IS NULL) OR
          (state = 'received' AND received_at IS NOT NULL AND staging_path IS NULL)
        )
      )
    ''');
    await database.execute('''
      CREATE INDEX capture_inbox_state_created
      ON capture_inbox(state, created_at)
    ''');
  }

  Future<void> _createCaptureSourceIdentityTable(Database database) async {
    await database.execute('''
      CREATE TABLE capture_source_identity (
        authenticated_source_id TEXT PRIMARY KEY NOT NULL,
        device_id TEXT NOT NULL,
        bound_at TEXT NOT NULL
      )
    ''');
  }

  Future<void> _createIndexes(Database database) async {
    await database.execute('''
      CREATE UNIQUE INDEX race_athletes_active_athlete_uq
      ON race_athletes(race_id, athlete_id)
      WHERE status = 'registered'
    ''');
    await database.execute('''
      CREATE UNIQUE INDEX race_athletes_active_bib_uq
      ON race_athletes(race_id, bib_number)
      WHERE status = 'registered'
    ''');
    await database.execute(
      'CREATE INDEX race_athletes_athlete_id ON race_athletes(athlete_id)',
    );
    await database.execute(
      'CREATE INDEX race_passages_recorded_at ON race_passages(recorded_at)',
    );
    await database.execute(
      'CREATE INDEX athletes_name ON athletes(last_name, first_name)',
    );
  }
}
