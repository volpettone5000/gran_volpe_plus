import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:gran_volpe_plus/features/races/data/race_local_data_source.dart';
import 'package:gran_volpe_plus/features/races/data/sqlite_race_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test(
    'persists race details across database reopen and prepares extensions',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'gran_volpe_test_',
      );
      final databasePath = path.join(directory.path, 'races.db');
      final database = await RaceDatabase().open(databasePath: databasePath);
      final repository = SqliteRaceRepository(RaceLocalDataSource(database));

      final created = await repository.createRace(
        const RaceConfiguration(
          name: 'Circuito di prova',
          date: null,
          type: RaceType.circuit,
          distanceKm: 2.5,
          mode: RaceMode.duration,
          durationHours: 6,
          captureMode: CaptureMode.secondSmartphoneWifi,
        ),
      );

      expect(created.id, greaterThan(0));
      expect(created.status, RaceStatus.notStarted);
      expect(created.createdAt.isUtc, isTrue);
      await database.close();

      final reopenedDatabase = await RaceDatabase().open(
        databasePath: databasePath,
      );
      final reopenedRepository = SqliteRaceRepository(
        RaceLocalDataSource(reopenedDatabase),
      );
      final loaded = await reopenedRepository.getRace(created.id);
      final tables = await reopenedDatabase.rawQuery(
        "SELECT name FROM sqlite_master WHERE type = 'table'",
      );

      expect(loaded, isNotNull);
      expect(loaded!.name, 'Circuito di prova');
      expect(loaded.distanceKm, 2.5);
      expect(loaded.mode, RaceMode.duration);
      expect(loaded.durationHours, 6);
      expect(loaded.captureMode, CaptureMode.secondSmartphoneWifi);
      expect(loaded.status, RaceStatus.notStarted);
      expect(
        tables.map((row) => row['name']),
        containsAll(['athletes', 'race_athletes', 'race_passages']),
      );

      await reopenedDatabase.close();
      await directory.delete(recursive: true);
    },
  );

  test('round trips every supported capture mode', () async {
    final database = await RaceDatabase().open(
      databasePath: inMemoryDatabasePath,
    );
    final repository = SqliteRaceRepository(RaceLocalDataSource(database));

    for (final captureMode in CaptureMode.values) {
      final created = await repository.createRace(
        RaceConfiguration(
          name: captureMode.name,
          date: DateTime(2026, 12, 20),
          type: RaceType.singleLap,
          distanceKm: 120,
          mode: RaceMode.distance,
          durationHours: null,
          captureMode: captureMode,
        ),
      );
      final loaded = await repository.getRace(created.id);

      expect(loaded?.captureMode, captureMode);
    }

    await database.close();
  });
}
