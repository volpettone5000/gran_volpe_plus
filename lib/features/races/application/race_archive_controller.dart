import 'package:flutter/foundation.dart';

import '../domain/race.dart';
import '../domain/race_repository.dart';

class RaceArchiveController extends ChangeNotifier {
  RaceArchiveController(this._repository);

  final RaceRepository _repository;

  bool isLoading = false;
  String? error;
  List<Race> races = const [];

  Future<void> load() async {
    isLoading = true;
    error = null;
    notifyListeners();
    try {
      races = await _repository.getRaces();
    } catch (exception) {
      error = 'Impossibile caricare l’archivio gare: $exception';
    } finally {
      isLoading = false;
      notifyListeners();
    }
  }
}
