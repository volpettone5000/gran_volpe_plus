import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

import 'package:gran_volpe_plus/features/races/data/race_database.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test(
    'v1 migration preserves IDs, race data, participants and passages',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_',
      );
      final databasePath = path.join(directory.path, 'legacy.db');
      final v1 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: (database) async {
            await database.execute('PRAGMA foreign_keys = ON');
          },
          onCreate: _createV1Schema,
        ),
      );
      await v1.insert('races', {
        'id': 17,
        'name': 'Gara storica',
        'race_date': '2026-09-10T00:00:00.000',
        'type': 'circuit',
        'distance_km': 4.2,
        'mode': 'duration',
        'duration_hours': 3,
        'capture_mode': 'secondSmartphoneWifi',
        'status': 'notStarted',
        'created_at': '2026-06-01T10:00:00.000Z',
      });
      await v1.insert('athletes', {
        'id': 23,
        'first_name': 'Ada',
        'last_name': 'Volpe',
        'created_at': '2026-06-02T10:00:00.000Z',
      });
      await v1.insert('race_athletes', {
        'id': 31,
        'race_id': 17,
        'athlete_id': 23,
        'bib_number': '007',
        'assigned_at': '2026-06-03T10:00:00.000Z',
      });
      await v1.insert('race_passages', {
        'id': 41,
        'race_athlete_id': 31,
        'passage_number': 1,
        'recorded_at': '2026-09-10T10:05:00.000Z',
      });
      await v1.insert('race_passages', {
        'id': 42,
        'race_athlete_id': 31,
        'passage_number': 2,
        'recorded_at': '2026-09-10T10:15:00.000Z',
      });
      await v1.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      final race = (await migrated.query('races')).single;
      final athlete = (await migrated.query('athletes')).single;
      final participation = (await migrated.query('race_athletes')).single;
      final passages = await migrated.query('race_passages', orderBy: 'id');
      final foreignKeyViolations = await migrated.rawQuery(
        'PRAGMA foreign_key_check',
      );
      final schemaVersion = await migrated.rawQuery('PRAGMA user_version');
      final foreignKeysEnabled = await migrated.rawQuery('PRAGMA foreign_keys');

      expect(race['id'], 17);
      expect(race['name'], 'Gara storica');
      expect(race['distance_km'], 4.2);
      expect(athlete['id'], 23);
      expect(athlete['archived_at'], isNull);
      expect(athlete['birth_year'], isNull);
      expect(athlete['team'], isNull);
      expect(participation['id'], 31);
      expect(participation['bib_number'], '007');
      expect(participation['status'], 'registered');
      expect(passages.map((row) => row['id']), [41, 42]);
      expect(passages.map((row) => row['race_athlete_id']), [31, 31]);
      expect(passages.map((row) => row['source']), ['manual', 'manual']);
      expect(foreignKeyViolations, isEmpty);
      expect(schemaVersion.single['user_version'], 9);
      expect(
        (await migrated.query('capture_camera_settings'))
            .single['photo_profile'],
        'standard',
      );
      expect(foreignKeysEnabled.single['foreign_keys'], 1);

      await migrated.update(
        'race_athletes',
        {'status': 'withdrawn'},
        where: 'id = ?',
        whereArgs: [31],
      );
      await migrated.insert('athletes', {
        'id': 24,
        'first_name': 'Luca',
        'last_name': 'Rossi',
        'created_at': '2026-06-04T10:00:00.000Z',
      });
      await migrated.insert('race_athletes', {
        'id': 32,
        'race_id': 17,
        'athlete_id': 24,
        'bib_number': '007',
        'assigned_at': '2026-06-05T10:00:00.000Z',
        'status': 'registered',
      });
      await migrated.update(
        'race_athletes',
        {'status': 'registered', 'bib_number': '008'},
        where: 'id = ?',
        whereArgs: [31],
      );
      expect(
        await migrated.query('race_passages', orderBy: 'id'),
        hasLength(2),
      );
      expect(await migrated.rawQuery('PRAGMA foreign_key_check'), isEmpty);

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );

  test(
    'v8 migration adds the default photographic profile and preserves data',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v8_',
      );
      final databasePath = path.join(directory.path, 'legacy_v8.db');
      final v8 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 8,
          onCreate: (database, version) async {
            await database.execute(
              'CREATE TABLE migration_marker (id INTEGER PRIMARY KEY, value TEXT NOT NULL)',
            );
          },
        ),
      );
      await v8.insert('migration_marker', {'id': 42, 'value': 'kept'});
      await v8.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      expect(await migrated.query('migration_marker'), [
        {'id': 42, 'value': 'kept'},
      ]);
      expect(
        (await migrated.query('capture_camera_settings'))
            .single['photo_profile'],
        'standard',
      );
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );

  test(
    'v2 migration adds optional athlete fields without changing records',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v2_',
      );
      final databasePath = path.join(directory.path, 'legacy_v2.db');
      final v2 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 2,
          onConfigure: (database) async {
            await database.execute('PRAGMA foreign_keys = ON');
          },
          onCreate: _createV2Schema,
        ),
      );
      await v2.insert('races', {'id': 5, 'name': 'Gara v2'});
      await v2.insert('athletes', {
        'id': 8,
        'first_name': 'Ada',
        'last_name': 'Volpe',
        'created_at': '2026-06-02T10:00:00.000Z',
      });
      await v2.insert('race_athletes', {
        'id': 13,
        'race_id': 5,
        'athlete_id': 8,
        'bib_number': '008',
        'assigned_at': '2026-06-03T10:00:00.000Z',
      });
      await v2.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      final athlete = (await migrated.query('athletes')).single;
      expect(athlete['id'], 8);
      expect(athlete['first_name'], 'Ada');
      expect(athlete['last_name'], 'Volpe');
      expect(athlete['birth_year'], isNull);
      expect(athlete['team'], isNull);
      expect((await migrated.query('race_athletes')).single['id'], 13);
      expect((await migrated.query('race_passages')), isEmpty);
      expect(await migrated.rawQuery('PRAGMA foreign_key_check'), isEmpty);
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );
  _registerV3MigrationTest();
  _registerV4MigrationTest();
  _registerV5MigrationTest();
}

Future<void> _createV2Schema(Database database, int version) async {
  await database.execute('''
    CREATE TABLE races (
      id INTEGER PRIMARY KEY,
      name TEXT NOT NULL,
      status TEXT,
      created_at TEXT
    )
  ''');
  await database.execute('''
    CREATE TABLE athletes (
      id INTEGER PRIMARY KEY,
      first_name TEXT NOT NULL,
      last_name TEXT NOT NULL,
      created_at TEXT NOT NULL,
      archived_at TEXT
    )
  ''');
  await database.execute('''
    CREATE TABLE race_athletes (
      id INTEGER PRIMARY KEY,
      race_id INTEGER NOT NULL REFERENCES races(id) ON DELETE CASCADE,
      athlete_id INTEGER NOT NULL REFERENCES athletes(id) ON DELETE RESTRICT,
      bib_number TEXT NOT NULL,
      assigned_at TEXT NOT NULL,
      status TEXT NOT NULL DEFAULT 'registered'
    )
  ''');
  await database.execute('''
    CREATE TABLE race_passages (
      id INTEGER PRIMARY KEY,
      race_athlete_id INTEGER NOT NULL
        REFERENCES race_athletes(id) ON DELETE CASCADE,
      passage_number INTEGER NOT NULL,
      recorded_at TEXT NOT NULL,
      UNIQUE (race_athlete_id, passage_number)
    )
  ''');
}

void _registerV3MigrationTest() {
  test(
    'v3 migration preserves legacy passages and creates audit storage',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v3_',
      );
      final databasePath = path.join(directory.path, 'legacy_v3.db');
      final v3 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 3,
          onConfigure: (database) async {
            await database.execute('PRAGMA foreign_keys = ON');
          },
          onCreate: _createV3Schema,
        ),
      );
      await v3.insert('races', {
        'id': 12,
        'name': 'Circuito v3',
        'status': 'running',
        'created_at': '2026-06-01T10:00:00.000Z',
      });
      await v3.insert('athletes', {
        'id': 14,
        'first_name': 'Luca',
        'last_name': 'Neri',
        'created_at': '2026-06-02T10:00:00.000Z',
      });
      await v3.insert('race_athletes', {
        'id': 15,
        'race_id': 12,
        'athlete_id': 14,
        'bib_number': '007',
        'assigned_at': '2026-06-03T10:00:00.000Z',
        'status': 'registered',
      });
      await v3.insert('race_passages', {
        'id': 19,
        'race_athlete_id': 15,
        'passage_number': 1,
        'recorded_at': '2026-06-03T10:15:00.123Z',
      });
      await v3.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      final race = (await migrated.query('races')).single;
      final athlete = (await migrated.query('athletes')).single;
      final passage = (await migrated.query('race_passages')).single;
      final tables = await migrated.rawQuery(
        "SELECT name FROM sqlite_master WHERE type = 'table'",
      );
      expect(race['status'], 'running');
      expect(race['started_at'], isNull);
      expect(race['finished_at'], isNull);
      expect(athlete['id'], 14);
      expect(passage['id'], 19);
      expect(passage['race_athlete_id'], 15);
      expect(passage['passage_number'], 1);
      expect(passage['recorded_at'], '2026-06-03T10:15:00.123Z');
      expect(passage['source'], 'manual');
      expect(passage['corrected_recorded_at'], isNull);
      expect(passage['cancelled_at'], isNull);
      expect(
        tables.map((row) => row['name']),
        contains('race_passage_corrections'),
      );
      expect(await migrated.rawQuery('PRAGMA foreign_key_check'), isEmpty);
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );
}

void _registerV4MigrationTest() {
  test(
    'v4 migration creates attribution audit without changing passage history',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v4_',
      );
      final databasePath = path.join(directory.path, 'legacy_v4.db');
      final v4 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 4,
          onConfigure: (database) async {
            await database.execute('PRAGMA foreign_keys = ON');
          },
          onCreate: _createV4Schema,
        ),
      );
      await v4.insert('races', {
        'id': 3,
        'name': 'Gara v4',
        'status': 'finished',
        'created_at': '2026-06-01T10:00:00.000Z',
        'started_at': '2026-06-03T10:00:00.000Z',
      });
      await v4.insert('athletes', {
        'id': 4,
        'first_name': 'Ada',
        'last_name': 'Volpe',
        'created_at': '2026-06-02T10:00:00.000Z',
      });
      await v4.insert('race_athletes', {
        'id': 5,
        'race_id': 3,
        'athlete_id': 4,
        'bib_number': '007',
        'assigned_at': '2026-06-03T10:00:00.000Z',
        'status': 'registered',
      });
      await v4.insert('race_passages', {
        'id': 6,
        'race_athlete_id': 5,
        'passage_number': 1,
        'recorded_at': '2026-06-03T10:10:00.000Z',
        'source': 'manual',
        'corrected_recorded_at': '2026-06-03T10:11:00.000Z',
        'corrected_at': '2026-06-03T10:12:00.000Z',
      });
      await v4.insert('race_passage_corrections', {
        'id': 7,
        'race_passage_id': 6,
        'previous_recorded_at': '2026-06-03T10:10:00.000Z',
        'corrected_recorded_at': '2026-06-03T10:11:00.000Z',
        'corrected_at': '2026-06-03T10:12:00.000Z',
        'reason': 'Correzione storica',
      });
      await v4.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      final passage = (await migrated.query('race_passages')).single;
      final timestampHistory = await migrated.query('race_passage_corrections');
      final tables = await migrated.rawQuery(
        "SELECT name FROM sqlite_master WHERE type = 'table'",
      );

      expect(passage['id'], 6);
      expect(passage['race_athlete_id'], 5);
      expect(passage['recorded_at'], '2026-06-03T10:10:00.000Z');
      expect(passage['corrected_recorded_at'], '2026-06-03T10:11:00.000Z');
      expect(timestampHistory.single['id'], 7);
      expect(timestampHistory.single['reason'], 'Correzione storica');
      expect(
        tables.map((row) => row['name']),
        contains('race_passage_attribution_corrections'),
      );
      expect(await migrated.rawQuery('PRAGMA foreign_key_check'), isEmpty);
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );
}

void _registerV5MigrationTest() {
  test(
    'v5 migration preserves records and adds capture storage and inbox',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v5_',
      );
      final databasePath = path.join(directory.path, 'legacy_v5.db');
      final v5 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 5,
          onCreate: (database, version) async {
            await database.execute('''
              CREATE TABLE existing_records (
                id INTEGER PRIMARY KEY,
                value TEXT NOT NULL
              )
            ''');
            await database.insert('existing_records', {
              'id': 42,
              'value': 'preserve-me',
            });
          },
        ),
      );
      await v5.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      final record = (await migrated.query('existing_records')).single;
      final tables = await migrated.rawQuery(
        "SELECT name FROM sqlite_master WHERE type = 'table'",
      );

      expect(record, {'id': 42, 'value': 'preserve-me'});
      expect(
        tables.map((row) => row['name']),
        containsAll([
          'capture_device_identity',
          'capture_storage_settings',
          'capture_outbox',
          'capture_inbox_settings',
          'capture_inbox',
          'capture_source_identity',
        ]),
      );
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );
      expect(await migrated.rawQuery('PRAGMA foreign_key_check'), isEmpty);

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );

  test(
    'v6 migration preserves all existing records and adds inbox tables',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v6_',
      );
      final databasePath = path.join(directory.path, 'legacy_v6.db');
      final v6 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 6,
          onCreate: (database, version) async {
            await database.execute('''
            CREATE TABLE existing_records (
              id INTEGER PRIMARY KEY,
              value TEXT NOT NULL
            )
          ''');
            await database.insert('existing_records', {
              'id': 42,
              'value': 'keep',
            });
            await database.execute('''
            CREATE TABLE capture_device_identity (
              singleton_id INTEGER PRIMARY KEY,
              device_id TEXT NOT NULL UNIQUE,
              created_at TEXT NOT NULL,
              next_sequence INTEGER NOT NULL
            )
          ''');
          },
        ),
      );
      await v6.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      expect(await migrated.query('existing_records'), [
        {'id': 42, 'value': 'keep'},
      ]);
      final tables = await migrated.rawQuery(
        "SELECT name FROM sqlite_master WHERE type = 'table'",
      );
      expect(tables.map((row) => row['name']), contains('capture_inbox'));
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );
      await migrated.close();
      await directory.delete(recursive: true);
    },
  );

  test(
    'v7 migration adds source identity binding without changing inbox rows',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_migration_v7_',
      );
      final databasePath = path.join(directory.path, 'legacy_v7.db');
      final v7 = await databaseFactory.openDatabase(
        databasePath,
        options: OpenDatabaseOptions(
          version: 7,
          onCreate: (database, version) async {
            await database.execute('''
            CREATE TABLE capture_inbox (
              capture_id TEXT PRIMARY KEY NOT NULL,
              authenticated_source_id TEXT NOT NULL,
              declared_device_id TEXT NOT NULL,
              created_at TEXT NOT NULL
            )
          ''');
            await database.insert('capture_inbox', {
              'capture_id': 'capture-kept',
              'authenticated_source_id': 'source-kept',
              'declared_device_id': 'device-kept',
              'created_at': '2026-12-22T12:00:00.000Z',
            });
          },
        ),
      );
      await v7.close();

      final migrated = await RaceDatabase().open(databasePath: databasePath);
      expect(await migrated.query('capture_inbox'), [
        {
          'capture_id': 'capture-kept',
          'authenticated_source_id': 'source-kept',
          'declared_device_id': 'device-kept',
          'created_at': '2026-12-22T12:00:00.000Z',
        },
      ]);
      expect(await migrated.query('capture_source_identity'), [
        {
          'authenticated_source_id': 'source-kept',
          'device_id': 'device-kept',
          'bound_at': '2026-12-22T12:00:00.000Z',
        },
      ]);
      expect(
        (await migrated.query(
          'sqlite_master',
          where: 'name = ?',
          whereArgs: ['capture_source_identity'],
        )),
        hasLength(1),
      );
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        9,
      );
      await migrated.close();
      await directory.delete(recursive: true);
    },
  );
}

Future<void> _createV4Schema(Database database, int version) async {
  await _createV3Schema(database, version);
  await database.execute('ALTER TABLE races ADD COLUMN started_at TEXT');
  await database.execute('ALTER TABLE races ADD COLUMN finished_at TEXT');
  await database.execute(
    "ALTER TABLE race_passages ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'",
  );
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
}

Future<void> _createV3Schema(Database database, int version) async {
  await _createV2Schema(database, version);
  await database.execute('ALTER TABLE athletes ADD COLUMN birth_year INTEGER');
  await database.execute('ALTER TABLE athletes ADD COLUMN team TEXT');
}

Future<void> _createV1Schema(Database database, int version) async {
  await database.execute('''
    CREATE TABLE races (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      name TEXT NOT NULL,
      race_date TEXT,
      type TEXT NOT NULL,
      distance_km REAL NOT NULL,
      mode TEXT NOT NULL,
      duration_hours INTEGER,
      capture_mode TEXT NOT NULL,
      status TEXT NOT NULL,
      created_at TEXT NOT NULL
    )
  ''');
  await database.execute('''
    CREATE TABLE athletes (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      first_name TEXT NOT NULL,
      last_name TEXT NOT NULL,
      created_at TEXT NOT NULL
    )
  ''');
  await database.execute('''
    CREATE TABLE race_athletes (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      race_id INTEGER NOT NULL REFERENCES races(id) ON DELETE CASCADE,
      athlete_id INTEGER NOT NULL REFERENCES athletes(id) ON DELETE RESTRICT,
      bib_number TEXT NOT NULL,
      assigned_at TEXT NOT NULL,
      UNIQUE (race_id, athlete_id),
      UNIQUE (race_id, bib_number)
    )
  ''');
  await database.execute('''
    CREATE TABLE race_passages (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      race_athlete_id INTEGER NOT NULL
        REFERENCES race_athletes(id) ON DELETE CASCADE,
      passage_number INTEGER NOT NULL,
      recorded_at TEXT NOT NULL,
      UNIQUE (race_athlete_id, passage_number)
    )
  ''');
}
