import '../../athletes/domain/athlete.dart';
import 'race_participation.dart';

enum RacePassageSource { manual, remote, camera }

class RacePassage {
  const RacePassage({
    required this.id,
    required this.participant,
    required this.passageNumber,
    required this.recordedAt,
    required this.source,
    required this.correctedRecordedAt,
    required this.correctedAt,
    required this.cancelledAt,
    required this.cancellationReason,
  });

  final int id;
  final RaceParticipant participant;
  final int passageNumber;
  final DateTime recordedAt;
  final RacePassageSource source;
  final DateTime? correctedRecordedAt;
  final DateTime? correctedAt;
  final DateTime? cancelledAt;
  final String? cancellationReason;

  DateTime get effectiveRecordedAt => correctedRecordedAt ?? recordedAt;
  bool get isCancelled => cancelledAt != null;
}

class RacePassageCorrection {
  const RacePassageCorrection({
    required this.id,
    required this.passageId,
    required this.previousRecordedAt,
    required this.correctedRecordedAt,
    required this.correctedAt,
    required this.reason,
  });

  final int id;
  final int passageId;
  final DateTime previousRecordedAt;
  final DateTime correctedRecordedAt;
  final DateTime correctedAt;
  final String? reason;
}

class RacePassageAttributionCorrection {
  const RacePassageAttributionCorrection({
    required this.id,
    required this.passageId,
    required this.previousParticipationId,
    required this.newParticipationId,
    required this.previousAthleteId,
    required this.newAthleteId,
    required this.previousAthleteName,
    required this.newAthleteName,
    required this.previousBibNumber,
    required this.newBibNumber,
    required this.previousPassageNumber,
    required this.newPassageNumber,
    required this.correctedAt,
  });

  final int id;
  final int passageId;
  final int previousParticipationId;
  final int newParticipationId;
  final int previousAthleteId;
  final int newAthleteId;
  final String previousAthleteName;
  final String newAthleteName;
  final String previousBibNumber;
  final String newBibNumber;
  final int previousPassageNumber;
  final int newPassageNumber;
  final DateTime correctedAt;
}

class RaceAthleteProgress {
  const RaceAthleteProgress({
    required this.athlete,
    required this.participationId,
    required this.completedLaps,
    required this.distanceKm,
    required this.finishAt,
  });

  final Athlete athlete;
  final int participationId;
  final int completedLaps;
  final double distanceKm;
  final DateTime? finishAt;
}
