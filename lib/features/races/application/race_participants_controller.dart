import 'package:flutter/foundation.dart';

import '../../athletes/domain/athlete.dart';
import '../../athletes/domain/athlete_repository.dart';
import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';

class RaceParticipantsController extends ChangeNotifier {
  RaceParticipantsController(
    this._athleteRepository,
    this._participationRepository,
    this.raceId,
  );

  final AthleteRepository _athleteRepository;
  final RaceParticipationRepository _participationRepository;
  final int raceId;

  List<RaceParticipant> participants = const [];
  List<Athlete> availableAthletes = const [];
  String query = '';
  String athleteQuery = '';
  String? athleteSearchError;
  bool isSearchingAthletes = false;
  String? error;
  bool isLoading = false;
  bool showWithdrawn = false;

  List<RaceParticipant> get filteredParticipants {
    final normalized = query.trim().toLowerCase();
    if (normalized.isEmpty) {
      return participants;
    }
    return participants
        .where((participant) {
          final name = participant.athlete.fullName.toLowerCase();
          final bib = participant.participation.bibNumber.toLowerCase();
          return name.contains(normalized) || bib.contains(normalized);
        })
        .toList(growable: false);
  }

  Future<void> load() async {
    isLoading = true;
    error = null;
    notifyListeners();
    try {
      participants = await _participationRepository.getParticipants(
        raceId,
        includeWithdrawn: showWithdrawn,
      );
    } catch (exception) {
      error = 'Impossibile caricare gli iscritti: $exception';
    } finally {
      isLoading = false;
      notifyListeners();
    }
  }

  void searchParticipants(String value) {
    query = value;
    notifyListeners();
  }

  Future<void> searchAthletes(String value) async {
    athleteQuery = value;
    isSearchingAthletes = true;
    athleteSearchError = null;
    notifyListeners();
    try {
      final found = await _athleteRepository.searchAthletes(value);
      availableAthletes = found
          .where(
            (athlete) => !participants.any(
              (participant) =>
                  participant.athlete.id == athlete.id &&
                  participant.participation.status ==
                      ParticipationStatus.registered,
            ),
          )
          .toList(growable: false);
    } catch (exception) {
      athleteSearchError = 'Ricerca atleti non riuscita: $exception';
    } finally {
      isSearchingAthletes = false;
      notifyListeners();
    }
  }

  Future<void> setShowWithdrawn(bool value) async {
    showWithdrawn = value;
    await load();
  }

  Future<void> registerAthlete({
    required int athleteId,
    required String bibNumber,
  }) async {
    await _participationRepository.registerAthlete(
      raceId: raceId,
      athleteId: athleteId,
      bibNumber: bibNumber,
    );
    await load();
  }

  Future<void> registerNewAthlete({
    required String firstName,
    required String lastName,
    required String bibNumber,
  }) async {
    await _participationRepository.registerNewAthlete(
      raceId: raceId,
      firstName: firstName,
      lastName: lastName,
      bibNumber: bibNumber,
    );
    await load();
  }

  Future<void> updateBib({
    required int participationId,
    required String bibNumber,
  }) async {
    await _participationRepository.updateBibNumber(
      participationId: participationId,
      bibNumber: bibNumber,
    );
    await load();
  }

  Future<void> withdraw(int participationId) async {
    await _participationRepository.withdrawParticipation(participationId);
    await load();
  }
}
