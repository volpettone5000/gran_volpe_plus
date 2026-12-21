import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

import 'package:gran_volpe_plus/features/athletes/data/athlete_local_data_source.dart';
import 'package:gran_volpe_plus/features/athletes/data/sqlite_athlete_repository.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:gran_volpe_plus/features/races/data/race_local_data_source.dart';
import 'package:gran_volpe_plus/features/races/data/race_participation_local_data_source.dart';
import 'package:gran_volpe_plus/features/races/data/race_passage_local_data_source.dart';
import 'package:gran_volpe_plus/features/races/data/sqlite_race_participation_repository.dart';
import 'package:gran_volpe_plus/features/races/data/sqlite_race_passage_repository.dart';
import 'package:gran_volpe_plus/features/races/data/sqlite_race_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';
import 'package:gran_volpe_plus/features/races/domain/race_participation.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test(
    'enforces active bib uniqueness per race and permits reuse elsewhere',
    () async {
      final database = await RaceDatabase().open(
        databasePath: inMemoryDatabasePath,
      );
      addTearDown(database.close);
      final athletes = SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      );
      final participations = SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      );
      final races = SqliteRaceRepository(RaceLocalDataSource(database));
      final firstRace = await races.createRace(_configuration('Prima gara'));
      final secondRace = await races.createRace(_configuration('Seconda gara'));
      final firstAthlete = await athletes.createAthlete(
        firstName: 'Ada',
        lastName: 'Volpe',
      );
      final secondAthlete = await athletes.createAthlete(
        firstName: 'Luca',
        lastName: 'Rossi',
      );

      final firstEntry = await participations.registerAthlete(
        raceId: firstRace.id,
        athleteId: firstAthlete.id,
        bibNumber: '007',
      );
      await expectLater(
        participations.registerAthlete(
          raceId: firstRace.id,
          athleteId: secondAthlete.id,
          bibNumber: '007',
        ),
        throwsA(isA<DuplicateBibNumberException>()),
      );

      final otherRaceEntry = await participations.registerAthlete(
        raceId: secondRace.id,
        athleteId: secondAthlete.id,
        bibNumber: '007',
      );

      expect(firstEntry.bibNumber, '007');
      expect(otherRaceEntry.bibNumber, '007');
      expect(await participations.countActiveParticipants(firstRace.id), 1);
      expect(await participations.countActiveParticipants(secondRace.id), 1);
    },
  );

  test(
    'withdrawal releases bib, preserves passages and supports re-entry',
    () async {
      final database = await RaceDatabase().open(
        databasePath: inMemoryDatabasePath,
      );
      addTearDown(database.close);
      final athletes = SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      );
      final participations = SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      );
      final passages = SqliteRacePassageRepository(
        RacePassageLocalDataSource(database),
      );
      final races = SqliteRaceRepository(RaceLocalDataSource(database));
      final race = await races.createRace(_configuration('Circuito'));
      final athlete = await athletes.createAthlete(
        firstName: 'Ada',
        lastName: 'Volpe',
        birthYear: 1997,
        team: 'Atletica Volpe',
      );
      final replacementAthlete = await athletes.createAthlete(
        firstName: 'Luca',
        lastName: 'Rossi',
      );
      final entry = await participations.registerAthlete(
        raceId: race.id,
        athleteId: athlete.id,
        bibNumber: '15',
      );
      await database.insert('race_passages', {
        'race_athlete_id': entry.id,
        'passage_number': 1,
        'recorded_at': '2026-09-10T10:05:00.000Z',
      });

      await participations.withdrawParticipation(entry.id);
      final reassignedBib = await participations.registerAthlete(
        raceId: race.id,
        athleteId: replacementAthlete.id,
        bibNumber: '15',
      );
      final reentered = await participations.registerAthlete(
        raceId: race.id,
        athleteId: athlete.id,
        bibNumber: '22',
      );
      final withdrawnAndActive = await participations.getParticipants(
        race.id,
        includeWithdrawn: true,
      );
      final passage = (await database.query('race_passages')).single;
      final savedAthlete = await athletes.searchAthletes('Ada Volpe');

      expect(reassignedBib.bibNumber, '15');
      expect(reentered.id, entry.id);
      expect(reentered.bibNumber, '22');
      expect(reentered.status, ParticipationStatus.registered);
      expect(withdrawnAndActive, hasLength(2));
      expect(passage['race_athlete_id'], entry.id);
      expect(await passages.countActivePassages(race.id), 1);
      expect(savedAthlete.single.id, athlete.id);
      expect(savedAthlete.single.birthYear, 1997);
      expect(savedAthlete.single.team, 'Atletica Volpe');
      final recoveredParticipant = (await participations.getParticipants(
        race.id,
      )).singleWhere((entry) => entry.athlete.id == athlete.id);
      expect(recoveredParticipant.athlete.birthYear, 1997);
      expect(recoveredParticipant.athlete.team, 'Atletica Volpe');
    },
  );

  test(
    'new athlete and participation roll back together on duplicate bib',
    () async {
      final database = await RaceDatabase().open(
        databasePath: inMemoryDatabasePath,
      );
      addTearDown(database.close);
      final athletes = SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      );
      final participations = SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      );
      final races = SqliteRaceRepository(RaceLocalDataSource(database));
      final race = await races.createRace(_configuration('Gara'));
      final existing = await athletes.createAthlete(
        firstName: 'Marta',
        lastName: 'Neri',
      );
      await participations.registerAthlete(
        raceId: race.id,
        athleteId: existing.id,
        bibNumber: '1',
      );
      final athleteCountBefore = (await database.rawQuery(
        'SELECT COUNT(*) AS count FROM athletes',
      )).single['count'];

      await expectLater(
        participations.registerNewAthlete(
          raceId: race.id,
          firstName: 'Nuovo',
          lastName: 'Atleta',
          bibNumber: '1',
        ),
        throwsA(isA<DuplicateBibNumberException>()),
      );

      expect(
        (await database.rawQuery('SELECT COUNT(*) AS count FROM athletes'))
            .single['count'],
        athleteCountBefore,
      );
    },
  );
}

RaceConfiguration _configuration(String name) {
  return RaceConfiguration(
    name: name,
    date: null,
    type: RaceType.circuit,
    distanceKm: 3.2,
    mode: RaceMode.distance,
    durationHours: null,
    captureMode: CaptureMode.smartphoneMainCamera,
  );
}
