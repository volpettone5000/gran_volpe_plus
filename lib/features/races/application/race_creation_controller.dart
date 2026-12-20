import 'package:flutter/foundation.dart';

import '../domain/race.dart';
import '../domain/race_configuration.dart';
import '../domain/race_repository.dart';

class RaceCreationController extends ChangeNotifier {
  RaceCreationController(this._repository);

  final RaceRepository _repository;

  bool isSaving = false;

  Future<Race> create(RaceConfiguration configuration) async {
    isSaving = true;
    notifyListeners();
    try {
      return await _repository.createRace(configuration);
    } finally {
      isSaving = false;
      notifyListeners();
    }
  }
}
