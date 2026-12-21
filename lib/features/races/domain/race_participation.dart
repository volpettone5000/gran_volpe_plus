import '../../athletes/domain/athlete.dart';

enum ParticipationStatus { registered, withdrawn }

class RaceParticipation {
  const RaceParticipation({
    required this.id,
    required this.raceId,
    required this.athleteId,
    required this.bibNumber,
    required this.status,
    required this.assignedAt,
  });

  final int id;
  final int raceId;
  final int athleteId;
  final String bibNumber;
  final ParticipationStatus status;
  final DateTime assignedAt;
}

class RaceParticipant {
  const RaceParticipant({required this.participation, required this.athlete});

  final RaceParticipation participation;
  final Athlete athlete;
}
