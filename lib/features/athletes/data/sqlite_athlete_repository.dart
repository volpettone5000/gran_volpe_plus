import '../domain/athlete.dart';
import '../domain/athlete_repository.dart';
import 'athlete_local_data_source.dart';

class SqliteAthleteRepository implements AthleteRepository {
  const SqliteAthleteRepository(this._dataSource);

  final AthleteLocalDataSource _dataSource;

  @override
  Future<List<Athlete>> searchAthletes(
    String query, {
    bool includeArchived = false,
  }) {
    return _dataSource.searchAthletes(query, includeArchived: includeArchived);
  }

  @override
  Future<List<Athlete>> findByName(
    String firstName,
    String lastName, {
    bool includeArchived = false,
  }) {
    return _dataSource.findByName(
      firstName,
      lastName,
      includeArchived: includeArchived,
    );
  }

  @override
  Future<Athlete> createAthlete({
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  }) {
    return _dataSource.createAthlete(
      firstName: firstName,
      lastName: lastName,
      birthYear: birthYear,
      team: team,
    );
  }

  @override
  Future<Athlete> updateAthlete({
    required int id,
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  }) {
    return _dataSource.updateAthlete(
      id: id,
      firstName: firstName,
      lastName: lastName,
      birthYear: birthYear,
      team: team,
    );
  }

  @override
  Future<void> archiveAthlete(int id) {
    return _dataSource.archiveAthlete(id);
  }

  @override
  Future<void> restoreAthlete(int id) {
    return _dataSource.restoreAthlete(id);
  }
}
