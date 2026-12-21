import 'package:flutter/foundation.dart';

import '../domain/athlete.dart';
import '../domain/athlete_repository.dart';

class AthleteDirectoryController extends ChangeNotifier {
  AthleteDirectoryController(this._repository);

  final AthleteRepository _repository;

  List<Athlete> athletes = const [];
  String query = '';
  String? error;
  bool isLoading = false;
  bool showArchived = false;

  Future<void> load() async {
    isLoading = true;
    error = null;
    notifyListeners();
    try {
      athletes = await _repository.searchAthletes(
        query,
        includeArchived: showArchived,
      );
    } catch (exception) {
      error = 'Impossibile caricare l’anagrafica atleti: $exception';
    } finally {
      isLoading = false;
      notifyListeners();
    }
  }

  Future<void> search(String value) async {
    query = value;
    await load();
  }

  Future<void> setShowArchived(bool value) async {
    showArchived = value;
    await load();
  }

  Future<void> archive(int athleteId) async {
    await _repository.archiveAthlete(athleteId);
    await load();
  }

  Future<void> restore(int athleteId) async {
    await _repository.restoreAthlete(athleteId);
    await load();
  }
}
