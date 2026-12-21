import 'athlete.dart';

abstract interface class AthleteRepository {
  Future<List<Athlete>> searchAthletes(
    String query, {
    bool includeArchived = false,
  });

  Future<List<Athlete>> findByName(
    String firstName,
    String lastName, {
    bool includeArchived = false,
  });

  Future<Athlete> createAthlete({
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  });

  Future<Athlete> updateAthlete({
    required int id,
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  });

  Future<void> archiveAthlete(int id);

  Future<void> restoreAthlete(int id);
}
