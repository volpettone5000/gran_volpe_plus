import 'race.dart';
import 'race_configuration.dart';

abstract interface class RaceRepository {
  Future<Race> createRace(RaceConfiguration configuration);

  Future<Race?> getRace(int id);

  Future<List<Race>> getRaces();
}
