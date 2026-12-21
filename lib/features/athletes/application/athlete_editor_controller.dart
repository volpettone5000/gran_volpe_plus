import 'package:flutter/foundation.dart';

import '../domain/athlete.dart';
import '../domain/athlete_repository.dart';

class AthleteEditorController extends ChangeNotifier {
  AthleteEditorController(this._repository, {this.athlete})
    : firstName = athlete?.firstName ?? '',
      lastName = athlete?.lastName ?? '',
      birthYear = athlete?.birthYear?.toString() ?? '',
      team = athlete?.team ?? '';

  final AthleteRepository _repository;
  final Athlete? athlete;

  String firstName;
  String lastName;
  String birthYear;
  String team;
  bool isSaving = false;
  String? error;

  bool get isValid =>
      firstName.trim().isNotEmpty &&
      lastName.trim().isNotEmpty &&
      birthYearValidationError == null;

  int? get birthYearValue {
    final value = birthYear.trim();
    return value.isEmpty ? null : int.tryParse(value);
  }

  String? get birthYearValidationError {
    final value = birthYear.trim();
    if (value.isEmpty) {
      return null;
    }
    if (!RegExp(r'^[0-9]{4}$').hasMatch(value)) {
      return 'Inserisci un anno composto da quattro cifre.';
    }
    if (int.parse(value) > DateTime.now().year) {
      return 'L’anno di nascita non può essere futuro.';
    }
    return null;
  }

  Future<Athlete?> save() async {
    if (!isValid || isSaving) {
      return null;
    }
    isSaving = true;
    error = null;
    notifyListeners();
    try {
      if (athlete == null) {
        return await _repository.createAthlete(
          firstName: firstName.trim(),
          lastName: lastName.trim(),
          birthYear: birthYearValue,
          team: team.trim(),
        );
      }
      return await _repository.updateAthlete(
        id: athlete!.id,
        firstName: firstName.trim(),
        lastName: lastName.trim(),
        birthYear: birthYearValue,
        team: team.trim(),
      );
    } catch (exception) {
      error = 'Impossibile salvare l’atleta: $exception';
      return null;
    } finally {
      isSaving = false;
      notifyListeners();
    }
  }
}
