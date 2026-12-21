import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

import 'package:gran_volpe_plus/features/athletes/data/athlete_local_data_source.dart';
import 'package:gran_volpe_plus/features/athletes/data/sqlite_athlete_repository.dart';
import 'package:gran_volpe_plus/features/races/application/csv_participant_import_controller.dart';
import 'package:gran_volpe_plus/features/races/data/csv_participant_parser.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:gran_volpe_plus/features/races/data/race_local_data_source.dart';
import 'package:gran_volpe_plus/features/races/data/race_participation_local_data_source.dart';
import 'package:gran_volpe_plus/features/races/data/sqlite_race_participation_repository.dart';
import 'package:gran_volpe_plus/features/races/data/sqlite_race_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test('parses quoted fields, reordered columns and reports invalid rows', () {
    const parser = CsvParticipantParser();
    final document = parser.parse(
      '\uFEFFPettorale,Cognome,Nome\n'
      '01,"Rossi, Bianchi",Ada\n'
      '02,Neri\n',
    );

    expect(document.error, isNull);
    expect(document.records, hasLength(2));
    expect(document.records.first.firstName, 'Ada');
    expect(document.records.first.lastName, 'Rossi, Bianchi');
    expect(document.records.first.bibNumber, '01');
    expect(document.records.last.errors, isNotEmpty);
    expect(parser.parse('Nome,Atleta,Pettorale\nAda,Volpe,1').error, isNotNull);
  });

  test(
    'preview blocks duplicates until corrected and confirms explicitly',
    () async {
      final database = await RaceDatabase().open(
        databasePath: inMemoryDatabasePath,
      );
      addTearDown(database.close);
      final athleteRepository = SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      );
      final participationRepository = SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      );
      final races = SqliteRaceRepository(RaceLocalDataSource(database));
      final race = await races.createRace(_configuration);
      final existing = await athleteRepository.createAthlete(
        firstName: 'Ada',
        lastName: 'Volpe',
        birthYear: 2000,
        team: 'Atletica Volpe',
      );
      final controller = CsvParticipantImportController(
        athleteRepository,
        participationRepository,
        const CsvParticipantParser(),
        raceId: race.id,
      );
      addTearDown(controller.dispose);

      await controller.loadCsv(
        'Nome,Cognome,Pettorale\nAda,Volpe,10\nLuca,Rossi,10',
      );
      expect(controller.canConfirm, isFalse);
      expect(controller.rows.first.selectedAthleteId, existing.id);
      expect(controller.rows.first.errors, isNotEmpty);

      controller.createNewProfile(3);
      controller.updateBibNumber(3, '11');
      expect(controller.canConfirm, isTrue);
      expect(await controller.confirmImport(), isTrue);
      final imported = await participationRepository.getParticipants(race.id);
      expect(imported, hasLength(2));
      expect(imported.map((entry) => entry.participation.bibNumber), [
        '10',
        '11',
      ]);
      expect(imported.first.athlete.birthYear, 2000);
      expect(imported.first.athlete.team, 'Atletica Volpe');
    },
  );

  test(
    'requires explicit resolution for ambiguous and archived athletes',
    () async {
      final database = await RaceDatabase().open(
        databasePath: inMemoryDatabasePath,
      );
      addTearDown(database.close);
      final athleteRepository = SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      );
      final participationRepository = SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      );
      final race = await SqliteRaceRepository(RaceLocalDataSource(database))
          .createRace(_configuration);
      final one = await athleteRepository.createAthlete(
        firstName: 'Alex',
        lastName: 'Neri',
      );
      await athleteRepository.createAthlete(
        firstName: 'Alex',
        lastName: 'Neri',
      );
      final archived = await athleteRepository.createAthlete(
        firstName: 'Sara',
        lastName: 'Blu',
        birthYear: 1999,
        team: 'Società Blu',
      );
      await athleteRepository.archiveAthlete(archived.id);

      final controller = CsvParticipantImportController(
        athleteRepository,
        participationRepository,
        const CsvParticipantParser(),
        raceId: race.id,
      );
      addTearDown(controller.dispose);
      await controller.loadCsv(
        'Nome,Cognome,Pettorale\nAlex,Neri,1\nSara,Blu,2',
      );

      expect(controller.canConfirm, isFalse);
      controller.selectAthlete(2, one.id);
      controller.setRestoreArchivedProfile(3, true);
      expect(controller.canConfirm, isTrue);
      expect(await controller.confirmImport(), isTrue);
      final restored = (await athleteRepository.searchAthletes('sara')).single;
      expect(restored.isArchived, isFalse);
      expect(restored.birthYear, 1999);
      expect(restored.team, 'Società Blu');
    },
  );
}

const _configuration = RaceConfiguration(
  name: 'Gara CSV',
  date: null,
  type: RaceType.singleLap,
  distanceKm: 20,
  mode: RaceMode.distance,
  durationHours: null,
  captureMode: CaptureMode.smartphoneMainCamera,
);
