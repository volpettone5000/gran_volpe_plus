import '../domain/race.dart';
import '../domain/race_configuration.dart';
import '../domain/race_repository.dart';
import 'race_local_data_source.dart';

class SqliteRaceRepository implements RaceRepository {
  const SqliteRaceRepository(this._dataSource);

  final RaceLocalDataSource _dataSource;

  @override
  Future<Race> createRace(RaceConfiguration configuration) {
    return _dataSource.createRace(configuration);
  }

  @override
  Future<Race?> getRace(int id) {
    return _dataSource.getRace(id);
  }

  @override
  Future<List<Race>> getRaces() {
    return _dataSource.getRaces();
  }

  @override
  Future<Race> startRace(int id) {
    return _dataSource.startRace(id);
  }

  @override
  Future<Race> finishRace(int id) {
    return _dataSource.finishRace(id);
  }
}
