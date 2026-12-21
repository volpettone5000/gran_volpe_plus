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
      expect(foreignKeyViolations, isEmpty);
      expect(schemaVersion.single['user_version'], 3);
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
      expect(await migrated.rawQuery('PRAGMA foreign_key_check'), isEmpty);
      expect(
        (await migrated.rawQuery('PRAGMA user_version')).single['user_version'],
        3,
      );

      await migrated.close();
      await directory.delete(recursive: true);
    },
  );
}

Future<void> _createV2Schema(Database database, int version) async {
  await database.execute('''
    CREATE TABLE races (
      id INTEGER PRIMARY KEY,
      name TEXT NOT NULL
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
