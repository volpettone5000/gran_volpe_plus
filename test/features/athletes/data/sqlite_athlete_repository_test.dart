import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

import 'package:gran_volpe_plus/features/athletes/data/athlete_local_data_source.dart';
import 'package:gran_volpe_plus/features/athletes/data/sqlite_athlete_repository.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test('creates, searches, edits, archives and restores an athlete', () async {
    final directory = await Directory.systemTemp.createTemp('athlete_test_');
    final databasePath = path.join(directory.path, 'athletes.db');
    final database = await RaceDatabase().open(databasePath: databasePath);
    final repository = SqliteAthleteRepository(
      AthleteLocalDataSource(database),
    );

    final created = await repository.createAthlete(
      firstName: 'Ada Maria',
      lastName: 'Volpe',
      birthYear: 2001,
      team: ' Atletica Volpe ',
    );
    expect(created.birthYear, 2001);
    expect(created.team, 'Atletica Volpe');
    expect(await repository.searchAthletes('ada'), hasLength(1));
    expect(await repository.searchAthletes('volpe'), hasLength(1));
    expect(await repository.searchAthletes('ada maria volpe'), hasLength(1));

    final updated = await repository.updateAthlete(
      id: created.id,
      firstName: 'Ada',
      lastName: 'Rossi',
      birthYear: 2002,
      team: 'Runners Rossi',
    );
    expect(updated.fullName, 'Ada Rossi');
    expect(updated.birthYear, 2002);
    expect(updated.team, 'Runners Rossi');

    await repository.archiveAthlete(created.id);
    expect(await repository.searchAthletes('ada'), isEmpty);
    expect(
      (await repository.searchAthletes(
        'ada',
        includeArchived: true,
      )).single.isArchived,
      isTrue,
    );
    await repository.restoreAthlete(created.id);
    await database.close();

    final reopened = await RaceDatabase().open(databasePath: databasePath);
    final reopenedRepository = SqliteAthleteRepository(
      AthleteLocalDataSource(reopened),
    );
    final saved = (await reopenedRepository.searchAthletes('rossi')).single;
    expect(saved.id, created.id);
    expect(saved.fullName, 'Ada Rossi');
    expect(saved.birthYear, 2002);
    expect(saved.team, 'Runners Rossi');
    expect(saved.isArchived, isFalse);

    await reopened.close();
    await directory.delete(recursive: true);
  });
}
