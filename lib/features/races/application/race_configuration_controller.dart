import 'package:flutter/foundation.dart';

import '../domain/race_configuration.dart';

class RaceConfigurationController extends ChangeNotifier {
  String name = '';
  String distanceKm = '';
  String durationHours = '';
  DateTime? date;
  RaceType type = RaceType.singleLap;
  RaceMode mode = RaceMode.distance;
  CaptureMode captureMode = CaptureMode.smartphoneMainCamera;

  bool _submitted = false;

  String? get nameError {
    if (!_submitted || name.trim().isNotEmpty) {
      return null;
    }
    return 'Inserisci il nome della gara.';
  }

  String? get distanceError {
    final value = distanceKm.trim();
    if (!_submitted) {
      return null;
    }

    if (value.isEmpty) {
      return 'Inserisci la distanza prevista in km.';
    }

    final parsed = double.tryParse(value.replaceAll(',', '.'));
    if (parsed == null || !parsed.isFinite || parsed <= 0) {
      return 'Inserisci una distanza valida.';
    }
    return null;
  }

  String? get durationError {
    if (!_submitted || mode != RaceMode.duration) {
      return null;
    }

    final parsed = int.tryParse(durationHours.trim());
    if (parsed == null || parsed <= 0) {
      return 'Inserisci una durata valida in ore.';
    }
    return null;
  }

  void updateName(String value) {
    name = value;
    notifyListeners();
  }

  void updateDistance(String value) {
    distanceKm = value;
    notifyListeners();
  }

  void updateDuration(String value) {
    durationHours = value;
    notifyListeners();
  }

  void updateDate(DateTime? value) {
    date = value;
    notifyListeners();
  }

  void updateType(RaceType value) {
    type = value;
    notifyListeners();
  }

  void updateMode(RaceMode value) {
    mode = value;
    notifyListeners();
  }

  void updateCaptureMode(CaptureMode value) {
    captureMode = value;
    notifyListeners();
  }

  RaceConfiguration? createConfiguration() {
    _submitted = true;
    final hasErrors =
        nameError != null || distanceError != null || durationError != null;
    notifyListeners();

    if (hasErrors) {
      return null;
    }

    return RaceConfiguration(
      name: name.trim(),
      date: date,
      type: type,
      distanceKm: double.parse(distanceKm.trim().replaceAll(',', '.')),
      mode: mode,
      durationHours: mode == RaceMode.duration
          ? int.parse(durationHours.trim())
          : null,
      captureMode: captureMode,
    );
  }
}
