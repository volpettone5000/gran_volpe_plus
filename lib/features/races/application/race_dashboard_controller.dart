import 'dart:async';

import 'package:flutter/foundation.dart';

import '../domain/race_participation_repository.dart';
import '../domain/race.dart';
import '../domain/race_passage_repository.dart';
import '../domain/race_repository.dart';

class RaceDashboardController extends ChangeNotifier {
  RaceDashboardController(
    this._raceRepository,
    this._participationRepository,
    this._passageRepository,
    this.race,
  ) : _now = DateTime.now().toUtc() {
    _ticker = Timer.periodic(const Duration(seconds: 1), (_) => tick());
  }

  final RaceRepository _raceRepository;
  final RaceParticipationRepository _participationRepository;
  final RacePassageRepository _passageRepository;
  late final Timer _ticker;

  Race race;
  int activeParticipants = 0;
  int passages = 0;
  DateTime _now;
  String? error;
  bool isLoading = false;

  Duration get elapsed {
    final startedAt = race.startedAt;
    if (startedAt == null) {
      return Duration.zero;
    }
    final end = race.finishedAt ?? _now;
    final duration = end.difference(startedAt);
    return duration.isNegative ? Duration.zero : duration;
  }

  Future<void> load() async {
    isLoading = true;
    error = null;
    notifyListeners();
    try {
      race = await _raceRepository.getRace(race.id) ?? race;
      activeParticipants = await _participationRepository
          .countActiveParticipants(race.id);
      passages = await _passageRepository.countActivePassages(race.id);
    } catch (exception) {
      error = 'Impossibile aggiornare i dati della gara: $exception';
    } finally {
      _now = DateTime.now().toUtc();
      isLoading = false;
      notifyListeners();
    }
  }

  Future<void> start() async {
    race = await _raceRepository.startRace(race.id);
    _now = DateTime.now().toUtc();
    error = null;
    notifyListeners();
  }

  Future<void> finish() async {
    race = await _raceRepository.finishRace(race.id);
    _now = DateTime.now().toUtc();
    error = null;
    await load();
  }

  void tick() {
    if (race.status == RaceStatus.running) {
      _now = DateTime.now().toUtc();
      notifyListeners();
    }
  }

  @override
  void dispose() {
    _ticker.cancel();
    super.dispose();
  }
}
