import 'package:flutter_test/flutter_test.dart';

import 'package:gran_volpe_plus/features/athletes/domain/athlete.dart';
import 'package:gran_volpe_plus/features/races/domain/race.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';
import 'package:gran_volpe_plus/features/races/domain/race_passage.dart';
import 'package:gran_volpe_plus/features/races/domain/race_participation.dart';
import 'package:gran_volpe_plus/features/races/domain/race_timing_calculator.dart';

void main() {
  final athlete = Athlete(
    id: 1,
    firstName: 'Ada',
    lastName: 'Volpe',
    createdAt: DateTime.utc(2026),
    archivedAt: null,
  );
  final participation = RaceParticipation(
    id: 7,
    raceId: 3,
    athleteId: athlete.id,
    bibNumber: '007',
    status: ParticipationStatus.registered,
    assignedAt: DateTime.utc(2026),
  );
  final participant = RaceParticipant(
    athlete: athlete,
    participation: participation,
  );

  test(
    'each valid circuit passage completes a lap and canceled ones do not',
    () {
      final race = _race(RaceType.circuit);
      final progress = RaceTimingCalculator.calculateAthleteProgress(
        race: race,
        athlete: athlete,
        participationId: participation.id,
        passages: [
          _passage(participant, 1, DateTime.utc(2026, 12, 21, 10)),
          _passage(participant, 2, DateTime.utc(2026, 12, 21, 10, 5)),
          _passage(
            participant,
            3,
            DateTime.utc(2026, 12, 21, 10, 10),
            cancelledAt: DateTime.utc(2026, 12, 21, 10, 11),
          ),
          _passage(participant, 4, DateTime.utc(2026, 12, 21, 10, 15)),
        ],
      );

      expect(progress.completedLaps, 3);
      expect(progress.distanceKm, 7.5);
      expect(progress.finishAt, isNull);
    },
  );

  test('single-lap finish is the first valid passage, not later crossings', () {
    final firstTime = DateTime.utc(2026, 12, 21, 10);
    final progress = RaceTimingCalculator.calculateAthleteProgress(
      race: _race(RaceType.singleLap),
      athlete: athlete,
      participationId: participation.id,
      passages: [
        _passage(participant, 2, DateTime.utc(2026, 12, 21, 10, 5)),
        _passage(participant, 1, firstTime),
        _passage(
          participant,
          3,
          DateTime.utc(2026, 12, 21, 10, 10),
          cancelledAt: DateTime.utc(2026, 12, 21, 10, 11),
        ),
      ],
    );

    expect(progress.completedLaps, 1);
    expect(progress.distanceKm, 5);
    expect(progress.finishAt, firstTime);
  });

  test('uses corrected timestamps and recalculates circuit splits', () {
    final race = _race(RaceType.circuit);
    final timings = RaceTimingCalculator.calculateAthletePassageTimings(
      race: race,
      participationId: participation.id,
      passages: [
        _passage(participant, 1, DateTime.utc(2026, 12, 21, 9, 4)),
        _passage(participant, 2, DateTime.utc(2026, 12, 21, 9, 9)),
        _passage(
          participant,
          3,
          DateTime.utc(2026, 12, 21, 9, 8),
          cancelledAt: DateTime.utc(2026, 12, 21, 9, 10),
        ),
        _passage(
          participant,
          4,
          DateTime.utc(2026, 12, 21, 9, 15),
          correctedRecordedAt: DateTime.utc(2026, 12, 21, 9, 7),
        ),
      ],
    );

    expect(timings.map((timing) => timing.passage.id), [1, 4, 2]);
    expect(timings.map((timing) => timing.lapNumber), [1, 2, 3]);
    expect(timings.map((timing) => timing.lapDuration), [
      const Duration(minutes: 4),
      const Duration(minutes: 3),
      const Duration(minutes: 2),
    ]);
    expect(timings.map((timing) => timing.raceDuration), [
      const Duration(minutes: 4),
      const Duration(minutes: 7),
      const Duration(minutes: 9),
    ]);
    expect(timings.map((timing) => timing.distanceKm), [2.5, 5, 7.5]);
  });

  test('single-lap extras are not counted as laps or additional distance', () {
    final firstTime = DateTime.utc(2026, 12, 21, 9, 5);
    final extraTime = DateTime.utc(2026, 12, 21, 9, 10);
    final timings = RaceTimingCalculator.calculateAthletePassageTimings(
      race: _race(RaceType.singleLap),
      participationId: participation.id,
      passages: [
        _passage(participant, 1, firstTime),
        _passage(participant, 2, extraTime),
      ],
    );
    final progress = RaceTimingCalculator.calculateAthleteProgress(
      race: _race(RaceType.singleLap),
      athlete: athlete,
      participationId: participation.id,
      passages: [
        _passage(participant, 1, firstTime),
        _passage(participant, 2, extraTime),
      ],
    );

    expect(timings.first.isFinish, isTrue);
    expect(timings.first.lapDuration, const Duration(minutes: 5));
    expect(timings.last.isAfterFinish, isTrue);
    expect(timings.last.lapNumber, isNull);
    expect(timings.last.lapDuration, isNull);
    expect(timings.last.intervalDuration, const Duration(minutes: 5));
    expect(timings.last.distanceKm, 5);
    expect(progress.completedLaps, 1);
    expect(progress.distanceKm, 5);
    expect(progress.finishAt, firstTime);
  });

  test('does not invent elapsed times when the race start is missing', () {
    final race = _race(RaceType.circuit, hasStart: false);
    final timings = RaceTimingCalculator.calculateAthletePassageTimings(
      race: race,
      participationId: participation.id,
      passages: [_passage(participant, 1, DateTime.utc(2026, 12, 21, 10))],
    );

    expect(timings.single.lapDuration, isNull);
    expect(timings.single.raceDuration, isNull);
    expect(timings.single.distanceKm, 2.5);
  });
}

Race _race(RaceType type, {bool hasStart = true}) {
  return Race(
    id: 3,
    name: 'Test',
    date: null,
    type: type,
    distanceKm: type == RaceType.circuit ? 2.5 : 5,
    mode: RaceMode.distance,
    durationHours: null,
    captureMode: CaptureMode.smartphoneMainCamera,
    status: RaceStatus.running,
    createdAt: DateTime.utc(2026),
    startedAt: hasStart ? DateTime.utc(2026, 12, 21, 9) : null,
  );
}

RacePassage _passage(
  RaceParticipant participant,
  int number,
  DateTime recordedAt, {
  DateTime? cancelledAt,
  DateTime? correctedRecordedAt,
}) {
  return RacePassage(
    id: number,
    participant: participant,
    passageNumber: number,
    recordedAt: recordedAt,
    source: RacePassageSource.manual,
    correctedRecordedAt: correctedRecordedAt,
    correctedAt: correctedRecordedAt == null ? null : recordedAt,
    cancelledAt: cancelledAt,
    cancellationReason: null,
  );
}
