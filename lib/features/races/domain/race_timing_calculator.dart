import '../../athletes/domain/athlete.dart';
import 'race.dart';
import 'race_configuration.dart';
import 'race_passage.dart';

class RaceTimingCalculator {
  const RaceTimingCalculator._();

  static List<RacePassageTiming> calculateAthletePassageTimings({
    required Race race,
    required int participationId,
    required Iterable<RacePassage> passages,
  }) {
    final validPassages =
        passages
            .where(
              (passage) =>
                  passage.participant.participation.id == participationId &&
                  !passage.isCancelled,
            )
            .toList()
          ..sort((first, second) {
            final timestampOrder = first.effectiveRecordedAt.compareTo(
              second.effectiveRecordedAt,
            );
            return timestampOrder == 0
                ? first.passageNumber.compareTo(second.passageNumber)
                : timestampOrder;
          });
    DateTime? previousPassageAt;
    final timings = <RacePassageTiming>[];
    for (var index = 0; index < validPassages.length; index++) {
      final passage = validPassages[index];
      final recordedAt = passage.effectiveRecordedAt;
      final isSingleLap = race.type == RaceType.singleLap;
      final isFinish = isSingleLap && index == 0;
      final lapNumber = isSingleLap ? (isFinish ? 1 : null) : index + 1;
      final lapDuration = isFinish || (!isSingleLap && index == 0)
          ? race.startedAt == null
                ? null
                : recordedAt.difference(race.startedAt!)
          : (!isSingleLap && previousPassageAt != null
                ? recordedAt.difference(previousPassageAt)
                : null);
      timings.add(
        RacePassageTiming(
          passage: passage,
          lapNumber: lapNumber,
          lapDuration: lapDuration,
          intervalDuration: isSingleLap && !isFinish
              ? recordedAt.difference(previousPassageAt!)
              : null,
          raceDuration: race.startedAt == null
              ? null
              : recordedAt.difference(race.startedAt!),
          distanceKm: isSingleLap
              ? race.distanceKm
              : (lapNumber ?? 0) * race.distanceKm,
          isFinish: isFinish,
        ),
      );
      previousPassageAt = recordedAt;
    }
    return List.unmodifiable(timings);
  }

  static RaceAthleteProgress calculateAthleteProgress({
    required Race race,
    required Athlete athlete,
    required int participationId,
    required Iterable<RacePassage> passages,
  }) {
    final timings = calculateAthletePassageTimings(
      race: race,
      participationId: participationId,
      passages: passages,
    );
    final lapCount = race.type == RaceType.singleLap
        ? (timings.isEmpty ? 0 : 1)
        : timings.length;
    return RaceAthleteProgress(
      athlete: athlete,
      participationId: participationId,
      completedLaps: lapCount,
      distanceKm: lapCount * race.distanceKm,
      finishAt: race.type == RaceType.singleLap && timings.isNotEmpty
          ? timings.first.passage.effectiveRecordedAt
          : null,
    );
  }
}

class RacePassageTiming {
  const RacePassageTiming({
    required this.passage,
    required this.lapNumber,
    required this.lapDuration,
    required this.intervalDuration,
    required this.raceDuration,
    required this.distanceKm,
    required this.isFinish,
  });

  final RacePassage passage;
  final int? lapNumber;
  final Duration? lapDuration;
  final Duration? intervalDuration;
  final Duration? raceDuration;
  final double distanceKm;
  final bool isFinish;

  bool get isAfterFinish => lapNumber == null && !isFinish;
}
