import 'dart:async';

import 'package:flutter/foundation.dart';

import '../domain/race.dart';
import '../domain/race_passage.dart';
import '../domain/race_passage_repository.dart';
import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';
import '../domain/race_repository.dart';
import '../domain/race_timing_calculator.dart';

class RaceTimingController extends ChangeNotifier {
  RaceTimingController(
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
  DateTime _now;

  Race race;
  List<RaceParticipant> participants = const [];
  List<RacePassage> passages = const [];
  Map<int, RaceAthleteProgress> progress = const {};
  Map<int, RacePassageTiming> passageTimings = const {};
  String? error;
  String? feedback;
  bool isLoading = false;
  bool isRecording = false;

  List<RacePassage> get recentPassages => passages.take(100).toList();

  Duration get elapsed {
    final startedAt = race.startedAt;
    if (startedAt == null) {
      return Duration.zero;
    }
    final duration = (race.finishedAt ?? _now).difference(startedAt);
    return duration.isNegative ? Duration.zero : duration;
  }

  Future<void> load() async {
    isLoading = true;
    error = null;
    notifyListeners();
    try {
      race = await _raceRepository.getRace(race.id) ?? race;
      _now = DateTime.now().toUtc();
      final loadedParticipants = await _participationRepository.getParticipants(
        race.id,
        includeWithdrawn: true,
      );
      final loadedPassages = await _passageRepository.getPassages(race.id);
      participants = loadedParticipants;
      passages = loadedPassages;
      _recalculateProgress();
    } catch (exception) {
      error = 'Impossibile caricare il cronometraggio: $exception';
    } finally {
      isLoading = false;
      notifyListeners();
    }
  }

  Future<bool> recordPassage(String bibNumber) async {
    final normalizedBib = bibNumber.trim();
    if (normalizedBib.isEmpty || isRecording) {
      return false;
    }
    if (race.status != RaceStatus.running) {
      error = 'Avvia la gara prima di registrare un passaggio.';
      feedback = null;
      notifyListeners();
      return false;
    }

    final capturedAt = DateTime.now().toUtc();
    isRecording = true;
    error = null;
    feedback = null;
    notifyListeners();
    try {
      final passage = await _passageRepository.recordPassage(
        raceId: race.id,
        bibNumber: normalizedBib,
        capturedAt: capturedAt,
      );
      if (!participants.any(
        (participant) =>
            participant.participation.id ==
            passage.participant.participation.id,
      )) {
        participants = [...participants, passage.participant];
      }
      passages =
          [passage, ...passages.where((existing) => existing.id != passage.id)]
            ..sort((first, second) {
              final timestampOrder = second.effectiveRecordedAt.compareTo(
                first.effectiveRecordedAt,
              );
              return timestampOrder == 0
                  ? second.passageNumber.compareTo(first.passageNumber)
                  : timestampOrder;
            });
      _recalculateProgress();
      final athleteProgress = progress[passage.participant.participation.id]!;
      feedback =
          'Passaggio registrato per ${passage.participant.athlete.fullName} '
          '(giro ${athleteProgress.completedLaps}).';
      return true;
    } catch (exception) {
      error = exception.toString();
      return false;
    } finally {
      isRecording = false;
      notifyListeners();
    }
  }

  Future<void> correctPassage({
    required int passageId,
    required DateTime correctedRecordedAt,
    String? reason,
  }) async {
    error = null;
    try {
      await _passageRepository.correctPassage(
        passageId: passageId,
        correctedRecordedAt: correctedRecordedAt,
        reason: reason,
      );
      await load();
    } catch (exception) {
      error = 'Correzione non riuscita: $exception';
      notifyListeners();
    }
  }

  RaceParticipant? findRegisteredParticipantByBibNumber(String bibNumber) {
    final normalizedBib = bibNumber.trim();
    if (normalizedBib.isEmpty) {
      return null;
    }
    final matches = participants
        .where(
          (participant) =>
              participant.participation.status ==
                  ParticipationStatus.registered &&
              participant.participation.bibNumber == normalizedBib,
        )
        .toList(growable: false);
    return matches.length == 1 ? matches.single : null;
  }

  Future<void> reassignPassage({
    required int passageId,
    required String newBibNumber,
  }) async {
    error = null;
    feedback = null;
    try {
      final reassignedPassage = await _passageRepository.reassignPassage(
        passageId: passageId,
        newBibNumber: newBibNumber,
      );
      await load();
      feedback =
          'Passaggio assegnato a ${reassignedPassage.participant.athlete.fullName} '
          '(pettorale ${reassignedPassage.participant.participation.bibNumber}).';
      notifyListeners();
    } catch (exception) {
      error = exception.toString();
      notifyListeners();
    }
  }

  Future<void> cancelPassage({required int passageId, String? reason}) async {
    error = null;
    try {
      await _passageRepository.cancelPassage(
        passageId: passageId,
        reason: reason,
      );
      await load();
    } catch (exception) {
      error = 'Annullamento non riuscito: $exception';
      notifyListeners();
    }
  }

  Future<List<RacePassageCorrection>> getCorrectionHistory(int passageId) {
    return _passageRepository.getCorrectionHistory(passageId);
  }

  Future<List<RacePassageAttributionCorrection>>
  getAttributionCorrectionHistory(int passageId) {
    return _passageRepository.getAttributionCorrectionHistory(passageId);
  }

  void tick() {
    if (race.status == RaceStatus.running) {
      _now = DateTime.now().toUtc();
      notifyListeners();
    }
  }

  void _recalculateProgress() {
    final updatedProgress = <int, RaceAthleteProgress>{};
    final updatedPassageTimings = <int, RacePassageTiming>{};
    for (final participant in participants) {
      final participationId = participant.participation.id;
      updatedProgress[participationId] =
          RaceTimingCalculator.calculateAthleteProgress(
            race: race,
            athlete: participant.athlete,
            participationId: participationId,
            passages: passages,
          );
      for (final timing in RaceTimingCalculator.calculateAthletePassageTimings(
        race: race,
        participationId: participationId,
        passages: passages,
      )) {
        updatedPassageTimings[timing.passage.id] = timing;
      }
    }
    progress = updatedProgress;
    passageTimings = updatedPassageTimings;
  }

  @override
  void dispose() {
    _ticker.cancel();
    super.dispose();
  }
}
