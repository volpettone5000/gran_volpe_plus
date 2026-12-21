import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';
import 'race_participation_local_data_source.dart';

class SqliteRaceParticipationRepository implements RaceParticipationRepository {
  const SqliteRaceParticipationRepository(this._dataSource);

  final RaceParticipationLocalDataSource _dataSource;

  @override
  Future<List<RaceParticipant>> getParticipants(
    int raceId, {
    bool includeWithdrawn = false,
  }) {
    return _dataSource.getParticipants(
      raceId,
      includeWithdrawn: includeWithdrawn,
    );
  }

  @override
  Future<RaceParticipation> registerAthlete({
    required int raceId,
    required int athleteId,
    required String bibNumber,
  }) {
    return _dataSource.registerAthlete(
      raceId: raceId,
      athleteId: athleteId,
      bibNumber: bibNumber,
    );
  }

  @override
  Future<RaceParticipant> registerNewAthlete({
    required int raceId,
    required String firstName,
    required String lastName,
    required String bibNumber,
  }) {
    return _dataSource.registerNewAthlete(
      raceId: raceId,
      firstName: firstName,
      lastName: lastName,
      bibNumber: bibNumber,
    );
  }

  @override
  Future<void> importParticipants({
    required int raceId,
    required List<RaceRegistrationDraft> entries,
  }) {
    return _dataSource.importParticipants(raceId: raceId, entries: entries);
  }

  @override
  Future<RaceParticipation> updateBibNumber({
    required int participationId,
    required String bibNumber,
  }) {
    return _dataSource.updateBibNumber(
      participationId: participationId,
      bibNumber: bibNumber,
    );
  }

  @override
  Future<void> withdrawParticipation(int participationId) {
    return _dataSource.withdrawParticipation(participationId);
  }

  @override
  Future<int> countActiveParticipants(int raceId) {
    return _dataSource.countActiveParticipants(raceId);
  }

  @override
  Future<int> countPassages(int raceId) {
    return _dataSource.countPassages(raceId);
  }
}
