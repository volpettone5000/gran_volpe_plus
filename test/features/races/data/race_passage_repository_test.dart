import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as path;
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
import 'package:gran_volpe_plus/features/races/domain/race.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';
import 'package:gran_volpe_plus/features/races/domain/race_passage_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race_timing_calculator.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  test('records repeated string bibs and preserves correction audit', () async {
    final database = await RaceDatabase().open(
      databasePath: inMemoryDatabasePath,
    );
    addTearDown(database.close);
    final race = await SqliteRaceRepository(RaceLocalDataSource(database))
        .createRace(_configuration(RaceType.circuit));
    final raceRepository = SqliteRaceRepository(RaceLocalDataSource(database));
    final athletes = SqliteAthleteRepository(AthleteLocalDataSource(database));
    final participants = SqliteRaceParticipationRepository(
      RaceParticipationLocalDataSource(database),
    );
    final passages = SqliteRacePassageRepository(
      RacePassageLocalDataSource(database),
    );
    final athlete = await athletes.createAthlete(
      firstName: 'Ada',
      lastName: 'Volpe',
    );
    await participants.registerAthlete(
      raceId: race.id,
      athleteId: athlete.id,
      bibNumber: '007',
    );
    await expectLater(
      passages.recordPassage(
        raceId: race.id,
        bibNumber: '007',
        capturedAt: DateTime.utc(2026, 12, 21, 10),
      ),
      throwsStateError,
    );
    await raceRepository.startRace(race.id);

    final originalTime = DateTime.utc(2026, 12, 21, 10, 1, 2, 345);
    final first = await passages.recordPassage(
      raceId: race.id,
      bibNumber: '007',
      capturedAt: originalTime,
    );
    final second = await passages.recordPassage(
      raceId: race.id,
      bibNumber: '007',
      capturedAt: DateTime.utc(2026, 12, 21, 10, 2),
    );
    expect(first.passageNumber, 1);
    expect(first.participant.participation.bibNumber, '007');
    expect(first.recordedAt, originalTime);
    expect(second.passageNumber, 2);
    expect(await passages.countActivePassages(race.id), 2);
    await expectLater(
      passages.recordPassage(
        raceId: race.id,
        bibNumber: '70',
        capturedAt: DateTime.now().toUtc(),
      ),
      throwsA(isA<UnregisteredBibNumberException>()),
    );

    final correctedTime = DateTime.utc(2026, 12, 21, 10, 1);
    final corrected = await passages.correctPassage(
      passageId: first.id,
      correctedRecordedAt: correctedTime,
      reason: 'Correzione manuale',
    );
    expect(corrected.recordedAt, originalTime);
    expect(corrected.correctedRecordedAt, correctedTime);
    expect(corrected.correctedAt, isNotNull);
    expect(corrected.correctedAt!.isUtc, isTrue);
    final correctionHistory = await passages.getCorrectionHistory(first.id);
    expect(correctionHistory, hasLength(1));
    expect(correctionHistory.single.previousRecordedAt, originalTime);
    expect(correctionHistory.single.correctedRecordedAt, correctedTime);
    expect(correctionHistory.single.reason, 'Correzione manuale');

    final cancelled = await passages.cancelPassage(
      passageId: first.id,
      reason: 'Inserimento errato',
    );
    expect(cancelled.isCancelled, isTrue);
    expect(cancelled.cancellationReason, 'Inserimento errato');
    expect(await passages.countActivePassages(race.id), 1);
    expect(await passages.getPassages(race.id), hasLength(2));
    await expectLater(
      passages.cancelPassage(passageId: first.id),
      throwsStateError,
    );
  });

  test('reassigns a passage to an existing participant and preserves complete audit', () async {
    final database = await RaceDatabase().open(
      databasePath: inMemoryDatabasePath,
    );
    addTearDown(database.close);
    final races = SqliteRaceRepository(RaceLocalDataSource(database));
    final participants = SqliteRaceParticipationRepository(
      RaceParticipationLocalDataSource(database),
    );
    final passages = SqliteRacePassageRepository(
      RacePassageLocalDataSource(database),
    );
    final race = await races.createRace(_configuration(RaceType.circuit));
    final athletes = SqliteAthleteRepository(AthleteLocalDataSource(database));
    final sourceAthlete = await athletes.createAthlete(
      firstName: 'Ada',
      lastName: 'Volpe',
    );
    final targetAthlete = await athletes.createAthlete(
      firstName: 'Luca',
      lastName: 'Neri',
    );
    final sourceParticipation = await participants.registerAthlete(
      raceId: race.id,
      athleteId: sourceAthlete.id,
      bibNumber: '007',
    );
    final targetParticipation = await participants.registerAthlete(
      raceId: race.id,
      athleteId: targetAthlete.id,
      bibNumber: '7',
    );
    final startedRace = await races.startRace(race.id);
    final start = startedRace.startedAt!;
    final sourceFirst = await passages.recordPassage(
      raceId: race.id,
      bibNumber: '007',
      capturedAt: start.add(const Duration(minutes: 5)),
    );
    final sourceSecond = await passages.recordPassage(
      raceId: race.id,
      bibNumber: '007',
      capturedAt: start.add(const Duration(minutes: 10)),
    );
    final targetFirst = await passages.recordPassage(
      raceId: race.id,
      bibNumber: '7',
      capturedAt: start.add(const Duration(minutes: 3)),
    );
    final correctedAt = start.add(const Duration(minutes: 4));
    final timestampCorrected = await passages.correctPassage(
      passageId: sourceFirst.id,
      correctedRecordedAt: correctedAt,
      reason: 'Ora verificata',
    );
    final finishedRace = await races.finishRace(race.id);

    final reassigned = await passages.reassignPassage(
      passageId: sourceFirst.id,
      newBibNumber: '7',
    );
    final reassignments = await passages.getAttributionCorrectionHistory(
      sourceFirst.id,
    );
    final timestampHistory = await passages.getCorrectionHistory(
      sourceFirst.id,
    );
    final loadedPassages = await passages.getPassages(race.id);
    final loadedParticipants = await participants.getParticipants(
      race.id,
      includeWithdrawn: true,
    );
    final sourceProgress = RaceTimingCalculator.calculateAthleteProgress(
      race: finishedRace,
      athlete: sourceAthlete,
      participationId: sourceParticipation.id,
      passages: loadedPassages,
    );
    final targetProgress = RaceTimingCalculator.calculateAthleteProgress(
      race: finishedRace,
      athlete: targetAthlete,
      participationId: targetParticipation.id,
      passages: loadedPassages,
    );
    final loadedTarget = loadedParticipants.singleWhere(
      (participant) => participant.participation.id == targetParticipation.id,
    );
    final targetTimings = RaceTimingCalculator.calculateAthletePassageTimings(
      race: finishedRace,
      participationId: loadedTarget.participation.id,
      passages: loadedPassages,
    );

    expect(reassigned.id, sourceFirst.id);
    expect(reassigned.participant.participation.id, targetParticipation.id);
    expect(reassigned.participant.athlete.fullName, 'Luca Neri');
    expect(reassigned.participant.participation.bibNumber, '7');
    expect(reassigned.passageNumber, 2);
    expect(reassigned.recordedAt, sourceFirst.recordedAt);
    expect(
      reassigned.correctedRecordedAt,
      timestampCorrected.correctedRecordedAt,
    );
    expect(reassigned.correctedAt, timestampCorrected.correctedAt);
    expect(timestampHistory, hasLength(1));
    expect(loadedPassages, hasLength(3));
    expect(loadedParticipants, hasLength(2));
    expect(
      loadedPassages.map((passage) => passage.id),
      containsAll([sourceFirst.id, sourceSecond.id, targetFirst.id]),
    );
    final sourceCurrentPassage = loadedPassages.singleWhere(
      (passage) =>
          passage.participant.participation.id == sourceParticipation.id,
    );
    expect(sourceCurrentPassage.id, sourceSecond.id);
    expect(sourceCurrentPassage.passageNumber, 2);
    expect(
      loadedPassages
          .where(
            (passage) =>
                passage.participant.participation.id == targetParticipation.id,
          )
          .map((passage) => passage.passageNumber)
          .toSet(),
      {1, 2},
    );
    expect(reassignments, hasLength(1));
    expect(
      reassignments.single.previousParticipationId,
      sourceParticipation.id,
    );
    expect(reassignments.single.newParticipationId, targetParticipation.id);
    expect(reassignments.single.previousAthleteId, sourceAthlete.id);
    expect(reassignments.single.newAthleteId, targetAthlete.id);
    expect(reassignments.single.previousAthleteName, 'Ada Volpe');
    expect(reassignments.single.newAthleteName, 'Luca Neri');
    expect(reassignments.single.previousBibNumber, '007');
    expect(reassignments.single.newBibNumber, '7');
    expect(reassignments.single.previousPassageNumber, 1);
    expect(reassignments.single.newPassageNumber, 2);
    expect(reassignments.single.correctedAt.isUtc, isTrue);
    expect(sourceProgress.completedLaps, 1);
    expect(sourceProgress.distanceKm, 2.5);
    expect(targetProgress.completedLaps, 2);
    expect(targetProgress.distanceKm, 5);
    expect(targetTimings.map((timing) => timing.passage.id), [
      targetFirst.id,
      sourceFirst.id,
    ]);
    expect(targetTimings.last.lapDuration, const Duration(minutes: 1));

    final reassignedBack = await passages.reassignPassage(
      passageId: sourceFirst.id,
      newBibNumber: '007',
    );
    final completeHistory = await passages.getAttributionCorrectionHistory(
      sourceFirst.id,
    );
    expect(reassignedBack.participant.participation.id, sourceParticipation.id);
    expect(completeHistory, hasLength(2));
    expect(completeHistory.last.previousAthleteName, 'Luca Neri');
    expect(completeHistory.last.newAthleteName, 'Ada Volpe');
    expect(completeHistory.last.previousBibNumber, '7');
    expect(completeHistory.last.newBibNumber, '007');
  });

  test(
    'rejects unknown and cancelled passages without adding audit rows',
    () async {
      final database = await RaceDatabase().open(
        databasePath: inMemoryDatabasePath,
      );
      addTearDown(database.close);
      final race = await SqliteRaceRepository(RaceLocalDataSource(database))
          .createRace(_configuration(RaceType.circuit));
      final races = SqliteRaceRepository(RaceLocalDataSource(database));
      final athletes = SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      );
      final participations = SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      );
      final passages = SqliteRacePassageRepository(
        RacePassageLocalDataSource(database),
      );
      final athlete = await athletes.createAthlete(
        firstName: 'Ada',
        lastName: 'Volpe',
      );
      await participations.registerAthlete(
        raceId: race.id,
        athleteId: athlete.id,
        bibNumber: '007',
      );
      final otherRace = await races.createRace(
        _configuration(RaceType.circuit),
      );
      final otherAthlete = await athletes.createAthlete(
        firstName: 'Luca',
        lastName: 'Neri',
      );
      await participations.registerAthlete(
        raceId: otherRace.id,
        athleteId: otherAthlete.id,
        bibNumber: '042',
      );
      final startedRace = await races.startRace(race.id);
      final passage = await passages.recordPassage(
        raceId: race.id,
        bibNumber: '007',
        capturedAt: startedRace.startedAt!,
      );

      await expectLater(
        passages.reassignPassage(passageId: passage.id, newBibNumber: '042'),
        throwsA(isA<UnregisteredBibNumberException>()),
      );
      expect(
        await passages.getAttributionCorrectionHistory(passage.id),
        isEmpty,
      );
      expect(
        (await passages.getPassages(race.id))
            .single
            .participant
            .participation
            .id,
        passage.participant.participation.id,
      );

      await passages.cancelPassage(passageId: passage.id);
      await expectLater(
        passages.reassignPassage(passageId: passage.id, newBibNumber: '042'),
        throwsStateError,
      );
      expect(
        await passages.getAttributionCorrectionHistory(passage.id),
        isEmpty,
      );
    },
  );

  test(
    'race start and passages survive closing and reopening SQLite',
    () async {
      final directory = await Directory.systemTemp.createTemp(
        'race_timing_reopen_',
      );
      final databasePath = path.join(directory.path, 'timing.db');
      final database = await RaceDatabase().open(databasePath: databasePath);
      final raceRepository = SqliteRaceRepository(
        RaceLocalDataSource(database),
      );
      final race = await raceRepository.createRace(
        _configuration(RaceType.circuit),
      );
      final athlete = await SqliteAthleteRepository(
        AthleteLocalDataSource(database),
      ).createAthlete(firstName: 'Luca', lastName: 'Neri');
      await SqliteRaceParticipationRepository(
        RaceParticipationLocalDataSource(database),
      ).registerAthlete(
        raceId: race.id,
        athleteId: athlete.id,
        bibNumber: '042',
      );
      final started = await raceRepository.startRace(race.id);
      final passage =
          await SqliteRacePassageRepository(
            RacePassageLocalDataSource(database),
          ).recordPassage(
            raceId: race.id,
            bibNumber: '042',
            capturedAt: DateTime.now().toUtc(),
          );
      await database.close();

      final reopened = await RaceDatabase().open(databasePath: databasePath);
      final loadedRace = await SqliteRaceRepository(
        RaceLocalDataSource(reopened),
      ).getRace(race.id);
      final loadedPassages = await SqliteRacePassageRepository(
        RacePassageLocalDataSource(reopened),
      ).getPassages(race.id);
      expect(loadedRace?.status, RaceStatus.running);
      expect(loadedRace?.startedAt, started.startedAt);
      expect(loadedRace?.startedAt, isNotNull);
      expect(loadedPassages.single.id, passage.id);
      expect(loadedPassages.single.participant.participation.bibNumber, '042');
      expect(loadedPassages.single.recordedAt, passage.recordedAt);

      await reopened.close();
      await directory.delete(recursive: true);
    },
  );
}

RaceConfiguration _configuration(RaceType type) {
  return RaceConfiguration(
    name: 'Gara manuale',
    date: null,
    type: type,
    distanceKm: 2.5,
    mode: RaceMode.distance,
    durationHours: null,
    captureMode: CaptureMode.smartphoneMainCamera,
  );
}
