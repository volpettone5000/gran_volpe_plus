import 'dart:convert';

import 'package:path/path.dart' as path;
import 'package:sqflite/sqflite.dart';

class RaceDatabase {
  static const databaseName = 'gran_volpe_plus.db';
  static const schemaVersion = 5;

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
