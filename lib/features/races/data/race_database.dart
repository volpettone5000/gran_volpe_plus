import 'package:path/path.dart' as path;
import 'package:sqflite/sqflite.dart';

class RaceDatabase {
  static const databaseName = 'gran_volpe_plus.db';
  static const schemaVersion = 1;

  Future<Database> open({String? databasePath}) async {
    final resolvedPath =
        databasePath ?? path.join(await getDatabasesPath(), databaseName);
    return openDatabase(
      resolvedPath,
      version: schemaVersion,
      onConfigure: (database) async {
        await database.execute('PRAGMA foreign_keys = ON');
      },
      onCreate: _createSchema,
    );
  }

  Future<void> _createSchema(Database database, int version) async {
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
        CHECK (
          (mode = 'distance' AND duration_hours IS NULL) OR
          (mode = 'duration' AND duration_hours > 0)
        )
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
        passage_number INTEGER NOT NULL CHECK (passage_number > 0),
        recorded_at TEXT NOT NULL,
        UNIQUE (race_athlete_id, passage_number)
      )
    ''');
    await database.execute(
      'CREATE INDEX race_athletes_athlete_id ON race_athletes(athlete_id)',
    );
    await database.execute(
      'CREATE INDEX race_passages_recorded_at ON race_passages(recorded_at)',
    );
  }
}
