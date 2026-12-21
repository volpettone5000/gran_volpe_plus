import 'package:flutter/foundation.dart';

import '../domain/race_participation_repository.dart';

class RaceDashboardController extends ChangeNotifier {
  RaceDashboardController(this._repository, this.raceId);

  final RaceParticipationRepository _repository;
  final int raceId;

  int activeParticipants = 0;
  int passages = 0;
  String? error;
  bool isLoading = false;

  Future<void> load() async {
    isLoading = true;
    error = null;
    notifyListeners();
    try {
      activeParticipants = await _repository.countActiveParticipants(raceId);
      passages = await _repository.countPassages(raceId);
    } catch (exception) {
      error = 'Impossibile aggiornare i dati della gara: $exception';
    } finally {
      isLoading = false;
      notifyListeners();
    }
  }
}
