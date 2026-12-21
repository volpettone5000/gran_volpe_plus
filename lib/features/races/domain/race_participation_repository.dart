import 'race_participation.dart';

abstract interface class RaceParticipationRepository {
  Future<List<RaceParticipant>> getParticipants(
    int raceId, {
    bool includeWithdrawn = false,
  });

  Future<RaceParticipation> registerAthlete({
    required int raceId,
    required int athleteId,
    required String bibNumber,
  });

  Future<RaceParticipant> registerNewAthlete({
    required int raceId,
    required String firstName,
    required String lastName,
    required String bibNumber,
  });

  Future<void> importParticipants({
    required int raceId,
    required List<RaceRegistrationDraft> entries,
  });

  Future<RaceParticipation> updateBibNumber({
    required int participationId,
    required String bibNumber,
  });

  Future<void> withdrawParticipation(int participationId);

  Future<int> countActiveParticipants(int raceId);

  Future<int> countPassages(int raceId);
}

class RaceRegistrationDraft {
  const RaceRegistrationDraft({
    required this.firstName,
    required this.lastName,
    required this.bibNumber,
    this.athleteId,
    this.restoreArchivedAthlete = false,
  });

  final String firstName;
  final String lastName;
  final String bibNumber;
  final int? athleteId;
  final bool restoreArchivedAthlete;
}
