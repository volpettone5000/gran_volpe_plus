import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'package:gran_volpe_plus/app.dart';
import 'package:gran_volpe_plus/features/athletes/domain/athlete.dart';
import 'package:gran_volpe_plus/features/athletes/domain/athlete_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';
import 'package:gran_volpe_plus/features/races/domain/race_participation.dart';
import 'package:gran_volpe_plus/features/races/domain/race_participation_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race_passage.dart';
import 'package:gran_volpe_plus/features/races/domain/race_passage_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race_repository.dart';
import 'package:gran_volpe_plus/features/races/presentation/race_participants_screen.dart';
import 'package:gran_volpe_plus/features/races/presentation/race_timing_screen.dart';

class _MemoryRaceRepository implements RaceRepository {
  final List<Race> _races = [];

  @override
  Future<Race> createRace(RaceConfiguration configuration) async {
    final race = Race(
      id: _races.length + 1,
      name: configuration.name,
      date: configuration.date,
      type: configuration.type,
      distanceKm: configuration.distanceKm,
      mode: configuration.mode,
      durationHours: configuration.durationHours,
      captureMode: configuration.captureMode,
      status: RaceStatus.notStarted,
      createdAt: DateTime.now().toUtc(),
    );
    _races.add(race);
    return race;
  }

  @override
  Future<Race?> getRace(int id) async {
    for (final race in _races) {
      if (race.id == id) {
        return race;
      }
    }
    return null;
  }

  @override
  Future<List<Race>> getRaces() async => List.unmodifiable(_races);

  @override
  Future<Race> startRace(int id) async {
    final race = (await getRace(id))!;
    final started = Race(
      id: race.id,
      name: race.name,
      date: race.date,
      type: race.type,
      distanceKm: race.distanceKm,
      mode: race.mode,
      durationHours: race.durationHours,
      captureMode: race.captureMode,
      status: RaceStatus.running,
      createdAt: race.createdAt,
      startedAt: DateTime.now().toUtc(),
      finishedAt: null,
    );
    _races[id - 1] = started;
    return started;
  }

  @override
  Future<Race> finishRace(int id) async {
    final race = (await getRace(id))!;
    final finished = Race(
      id: race.id,
      name: race.name,
      date: race.date,
      type: race.type,
      distanceKm: race.distanceKm,
      mode: race.mode,
      durationHours: race.durationHours,
      captureMode: race.captureMode,
      status: RaceStatus.finished,
      createdAt: race.createdAt,
      startedAt: race.startedAt,
      finishedAt: DateTime.now().toUtc(),
    );
    _races[id - 1] = finished;
    return finished;
  }
}

class _MemoryAthleteRepository implements AthleteRepository {
  final List<Athlete> _athletes = [];
  int _nextId = 1;

  @override
  Future<Athlete> createAthlete({
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  }) async {
    final athlete = Athlete(
      id: _nextId++,
      firstName: firstName,
      lastName: lastName,
      createdAt: DateTime.now().toUtc(),
      archivedAt: null,
      birthYear: birthYear,
      team: team,
    );
    _athletes.add(athlete);
    return athlete;
  }

  @override
  Future<void> archiveAthlete(int id) async {
    final index = _athletes.indexWhere((athlete) => athlete.id == id);
    final athlete = _athletes[index];
    _athletes[index] = Athlete(
      id: athlete.id,
      firstName: athlete.firstName,
      lastName: athlete.lastName,
      createdAt: athlete.createdAt,
      archivedAt: DateTime.now().toUtc(),
      birthYear: athlete.birthYear,
      team: athlete.team,
    );
  }

  @override
  Future<List<Athlete>> findByName(
    String firstName,
    String lastName, {
    bool includeArchived = false,
  }) async {
    return _athletes
        .where(
          (athlete) =>
              athlete.firstName.toLowerCase() == firstName.toLowerCase() &&
              athlete.lastName.toLowerCase() == lastName.toLowerCase() &&
              (includeArchived || !athlete.isArchived),
        )
        .toList();
  }

  @override
  Future<void> restoreAthlete(int id) async {
    final index = _athletes.indexWhere((athlete) => athlete.id == id);
    final athlete = _athletes[index];
    _athletes[index] = Athlete(
      id: athlete.id,
      firstName: athlete.firstName,
      lastName: athlete.lastName,
      createdAt: athlete.createdAt,
      archivedAt: null,
      birthYear: athlete.birthYear,
      team: athlete.team,
    );
  }

  @override
  Future<List<Athlete>> searchAthletes(
    String query, {
    bool includeArchived = false,
  }) async {
    final normalized = query.toLowerCase();
    return _athletes
        .where(
          (athlete) =>
              (includeArchived || !athlete.isArchived) &&
              athlete.fullName.toLowerCase().contains(normalized),
        )
        .toList();
  }

  @override
  Future<Athlete> updateAthlete({
    required int id,
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  }) async {
    final index = _athletes.indexWhere((athlete) => athlete.id == id);
    final athlete = _athletes[index];
    final updated = Athlete(
      id: athlete.id,
      firstName: firstName,
      lastName: lastName,
      createdAt: athlete.createdAt,
      archivedAt: athlete.archivedAt,
      birthYear: birthYear,
      team: team,
    );
    _athletes[index] = updated;
    return updated;
  }
}

class _MemoryParticipationRepository implements RaceParticipationRepository {
  _MemoryParticipationRepository(this._athleteRepository);

  final _MemoryAthleteRepository _athleteRepository;
  final List<RaceParticipant> _participants = [];
  int _nextId = 1;

  @override
  Future<int> countActiveParticipants(int raceId) async => _participants
      .where(
        (entry) =>
            entry.participation.raceId == raceId &&
            entry.participation.status == ParticipationStatus.registered,
      )
      .length;

  @override
  Future<List<RaceParticipant>> getParticipants(
    int raceId, {
    bool includeWithdrawn = false,
  }) async => _participants
      .where(
        (entry) =>
            entry.participation.raceId == raceId &&
            (includeWithdrawn ||
                entry.participation.status == ParticipationStatus.registered),
      )
      .toList();

  @override
  Future<void> importParticipants({
    required int raceId,
    required List<RaceRegistrationDraft> entries,
  }) async {}

  @override
  Future<RaceParticipation> registerAthlete({
    required int raceId,
    required int athleteId,
    required String bibNumber,
  }) async {
    final athlete = (await _athleteRepository.searchAthletes(''))
        .firstWhere((item) => item.id == athleteId);
    final entry = RaceParticipant(
      athlete: athlete,
      participation: RaceParticipation(
        id: _nextId++,
        raceId: raceId,
        athleteId: athleteId,
        bibNumber: bibNumber,
        status: ParticipationStatus.registered,
        assignedAt: DateTime.now().toUtc(),
      ),
    );
    _participants.add(entry);
    return entry.participation;
  }

  @override
  Future<RaceParticipant> registerNewAthlete({
    required int raceId,
    required String firstName,
    required String lastName,
    required String bibNumber,
  }) async {
    final athlete = await _athleteRepository.createAthlete(
      firstName: firstName,
      lastName: lastName,
    );
    await registerAthlete(
      raceId: raceId,
      athleteId: athlete.id,
      bibNumber: bibNumber,
    );
    return _participants.last;
  }

  @override
  Future<RaceParticipation> updateBibNumber({
    required int participationId,
    required String bibNumber,
  }) async {
    final index = _participants.indexWhere(
      (entry) => entry.participation.id == participationId,
    );
    final entry = _participants[index];
    final updated = RaceParticipation(
      id: entry.participation.id,
      raceId: entry.participation.raceId,
      athleteId: entry.participation.athleteId,
      bibNumber: bibNumber,
      status: entry.participation.status,
      assignedAt: entry.participation.assignedAt,
    );
    _participants[index] = RaceParticipant(
      athlete: entry.athlete,
      participation: updated,
    );
    return updated;
  }

  @override
  Future<void> withdrawParticipation(int participationId) async {
    final index = _participants.indexWhere(
      (entry) => entry.participation.id == participationId,
    );
    final entry = _participants[index];
    final updated = RaceParticipation(
      id: entry.participation.id,
      raceId: entry.participation.raceId,
      athleteId: entry.participation.athleteId,
      bibNumber: entry.participation.bibNumber,
      status: ParticipationStatus.withdrawn,
      assignedAt: entry.participation.assignedAt,
    );
    _participants[index] = RaceParticipant(
      athlete: entry.athlete,
      participation: updated,
    );
  }
}

class _MemoryPassageRepository implements RacePassageRepository {
  _MemoryPassageRepository(this._races, this._participations);

  final _MemoryRaceRepository _races;
  final _MemoryParticipationRepository _participations;
  final List<RacePassage> _passages = [];
  final Map<int, List<RacePassageCorrection>> _corrections = {};
  final Map<int, List<RacePassageAttributionCorrection>>
  _attributionCorrections = {};
  int _nextId = 1;
  int _nextCorrectionId = 1;

  @override
  Future<List<RacePassage>> getPassages(int raceId, {int? limit}) async {
    final result =
        _passages
            .where(
              (passage) => passage.participant.participation.raceId == raceId,
            )
            .toList()
          ..sort(
            (first, second) =>
                second.effectiveRecordedAt.compareTo(first.effectiveRecordedAt),
          );
    return limit == null ? result : result.take(limit).toList();
  }

  @override
  Future<RacePassage> recordPassage({
    required int raceId,
    required String bibNumber,
    required DateTime capturedAt,
    RacePassageSource source = RacePassageSource.manual,
  }) async {
    final race = await _races.getRace(raceId);
    if (race?.status != RaceStatus.running) {
      throw StateError('La gara non è in corso.');
    }
    final registered = (await _participations.getParticipants(raceId))
        .where((entry) => entry.participation.bibNumber == bibNumber.trim());
    if (registered.isEmpty) {
      throw UnregisteredBibNumberException(bibNumber);
    }
    final participant = registered.single;
    final number =
        _passages
            .where(
              (passage) =>
                  passage.participant.participation.id ==
                  participant.participation.id,
            )
            .fold<int>(
              0,
              (maximum, passage) => passage.passageNumber > maximum
                  ? passage.passageNumber
                  : maximum,
            ) +
        1;
    final passage = RacePassage(
      id: _nextId++,
      participant: participant,
      passageNumber: number,
      recordedAt: capturedAt,
      source: source,
      correctedRecordedAt: null,
      correctedAt: null,
      cancelledAt: null,
      cancellationReason: null,
    );
    _passages.add(passage);
    return passage;
  }

  @override
  Future<RacePassage> correctPassage({
    required int passageId,
    required DateTime correctedRecordedAt,
    String? reason,
  }) async {
    final index = _passages.indexWhere((passage) => passage.id == passageId);
    final passage = _passages[index];
    final correctedAt = DateTime.now().toUtc();
    final history = _corrections.putIfAbsent(passageId, () => []);
    history.add(
      RacePassageCorrection(
        id: _nextCorrectionId++,
        passageId: passageId,
        previousRecordedAt: passage.effectiveRecordedAt,
        correctedRecordedAt: correctedRecordedAt,
        correctedAt: correctedAt,
        reason: reason,
      ),
    );
    final corrected = RacePassage(
      id: passage.id,
      participant: passage.participant,
      passageNumber: passage.passageNumber,
      recordedAt: passage.recordedAt,
      source: passage.source,
      correctedRecordedAt: correctedRecordedAt,
      correctedAt: correctedAt,
      cancelledAt: passage.cancelledAt,
      cancellationReason: passage.cancellationReason,
    );
    _passages[index] = corrected;
    return corrected;
  }

  @override
  Future<RacePassage> reassignPassage({
    required int passageId,
    required String newBibNumber,
  }) async {
    final index = _passages.indexWhere((passage) => passage.id == passageId);
    final passage = _passages[index];
    if (passage.isCancelled) {
      throw StateError('Passaggio annullato.');
    }
    final newParticipant =
        (await _participations.getParticipants(
          passage.participant.participation.raceId,
        )).singleWhere(
          (participant) =>
              participant.participation.bibNumber == newBibNumber.trim(),
          orElse: () => throw UnregisteredBibNumberException(newBibNumber),
        );
    if (newParticipant.participation.id ==
        passage.participant.participation.id) {
      return passage;
    }
    final newPassageNumber =
        _passages
            .where(
              (existing) =>
                  existing.participant.participation.id ==
                  newParticipant.participation.id,
            )
            .fold<int>(
              0,
              (maximum, existing) => existing.passageNumber > maximum
                  ? existing.passageNumber
                  : maximum,
            ) +
        1;
    final correctedAt = DateTime.now().toUtc();
    final history = _attributionCorrections.putIfAbsent(passageId, () => []);
    history.add(
      RacePassageAttributionCorrection(
        id: _nextCorrectionId++,
        passageId: passage.id,
        previousParticipationId: passage.participant.participation.id,
        newParticipationId: newParticipant.participation.id,
        previousAthleteId: passage.participant.athlete.id,
        newAthleteId: newParticipant.athlete.id,
        previousAthleteName: passage.participant.athlete.fullName,
        newAthleteName: newParticipant.athlete.fullName,
        previousBibNumber: passage.participant.participation.bibNumber,
        newBibNumber: newParticipant.participation.bibNumber,
        previousPassageNumber: passage.passageNumber,
        newPassageNumber: newPassageNumber,
        correctedAt: correctedAt,
      ),
    );
    final updated = RacePassage(
      id: passage.id,
      participant: newParticipant,
      passageNumber: newPassageNumber,
      recordedAt: passage.recordedAt,
      source: passage.source,
      correctedRecordedAt: passage.correctedRecordedAt,
      correctedAt: passage.correctedAt,
      cancelledAt: passage.cancelledAt,
      cancellationReason: passage.cancellationReason,
    );
    _passages[index] = updated;
    return updated;
  }

  @override
  Future<List<RacePassageCorrection>> getCorrectionHistory(
    int passageId,
  ) async {
    return List.unmodifiable(_corrections[passageId] ?? const []);
  }

  @override
  Future<List<RacePassageAttributionCorrection>>
  getAttributionCorrectionHistory(int passageId) async {
    return List.unmodifiable(_attributionCorrections[passageId] ?? const []);
  }

  @override
  Future<RacePassage> cancelPassage({
    required int passageId,
    String? reason,
  }) async {
    final index = _passages.indexWhere((passage) => passage.id == passageId);
    final passage = _passages[index];
    final cancelled = RacePassage(
      id: passage.id,
      participant: passage.participant,
      passageNumber: passage.passageNumber,
      recordedAt: passage.recordedAt,
      source: passage.source,
      correctedRecordedAt: passage.correctedRecordedAt,
      correctedAt: passage.correctedAt,
      cancelledAt: DateTime.now().toUtc(),
      cancellationReason: reason,
    );
    _passages[index] = cancelled;
    return cancelled;
  }

  @override
  Future<int> countActivePassages(int raceId) async => _passages
      .where(
        (passage) =>
            passage.participant.participation.raceId == raceId &&
            !passage.isCancelled,
      )
      .length;
}

Widget _appWithMemoryRepositories() {
  final athletes = _MemoryAthleteRepository();
  final races = _MemoryRaceRepository();
  final participations = _MemoryParticipationRepository(athletes);
  return GranVolpePlusApp(
    raceRepository: races,
    athleteRepository: athletes,
    participationRepository: participations,
    passageRepository: _MemoryPassageRepository(races, participations),
  );
}

void main() {
  testWidgets('home displays the main sections with Material 3', (
    WidgetTester tester,
  ) async {
    await tester.pumpWidget(_appWithMemoryRepositories());

    final app = tester.widget<MaterialApp>(find.byType(MaterialApp));
    expect(app.theme!.useMaterial3, isTrue);
    expect(find.text('GRAN VOLPE PLUS'), findsOneWidget);
    expect(find.text('by VolpeLabs'), findsOneWidget);
    expect(find.text('Nuova gara'), findsOneWidget);
    expect(find.text('Gestione atleti'), findsOneWidget);
    expect(find.text('Archivio gare'), findsOneWidget);
    expect(find.text('Impostazioni'), findsOneWidget);
    expect(find.text('Connessione dispositivi'), findsOneWidget);
  });

  testWidgets('opens the host or client pairing flow from home', (
    WidgetTester tester,
  ) async {
    await tester.pumpWidget(_appWithMemoryRepositories());

    await tester.ensureVisible(find.text('Connessione dispositivi'));
    await tester.tap(find.text('Connessione dispositivi'));
    await tester.pumpAndSettle();

    expect(find.text('Crea sessione e mostra QR'), findsOneWidget);
    expect(find.text('Scansiona QR'), findsOneWidget);
  });

  testWidgets('creates a race, opens its dashboard and lists it in archive', (
    WidgetTester tester,
  ) async {
    await tester.pumpWidget(_appWithMemoryRepositories());

    await tester.tap(find.text('Inizia'));
    await tester.pumpAndSettle();
    expect(find.text('Configura la gara'), findsOneWidget);

    await tester.ensureVisible(find.text('Crea gara'));
    await tester.tap(find.text('Crea gara'));
    await tester.pumpAndSettle();
    expect(find.text('Inserisci il nome della gara.'), findsOneWidget);
    expect(find.text('Inserisci la distanza prevista in km.'), findsOneWidget);

    await tester.enterText(
      find.widgetWithText(TextFormField, 'Nome della gara *'),
      'Gara di prova',
    );
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Lunghezza del percorso (km) *'),
      '35.5',
    );
    await tester.ensureVisible(find.text('Durata'));
    await tester.tap(find.text('Durata'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Durata prevista (ore) *'),
      '3',
    );
    await tester.ensureVisible(find.text('Secondo smartphone via Wi-Fi'));
    await tester.tap(find.text('Secondo smartphone via Wi-Fi'));
    await tester.ensureVisible(find.text('Crea gara'));
    await tester.tap(find.text('Crea gara'));
    await tester.pumpAndSettle();

    expect(find.text('Dashboard gara'), findsOneWidget);
    expect(find.text('Gara di prova'), findsOneWidget);
    expect(find.text('Secondo smartphone via Wi-Fi'), findsOneWidget);
    expect(find.text('Non avviata'), findsOneWidget);
    expect(find.text('Avvia gara'), findsOneWidget);
    await tester.tap(find.text('Avvia gara'));
    await tester.pumpAndSettle();
    expect(find.text('In corso'), findsOneWidget);
    expect(find.text('Registra passaggi'), findsOneWidget);

    await tester.tap(find.byTooltip('Archivio gare'));
    await tester.pumpAndSettle();
    expect(find.text('Archivio gare'), findsOneWidget);
    expect(find.text('Gara di prova'), findsOneWidget);
  });

  testWidgets('home opens athlete directory and supports athlete editing', (
    WidgetTester tester,
  ) async {
    final athletes = _MemoryAthleteRepository();
    final participations = _MemoryParticipationRepository(athletes);
    final races = _MemoryRaceRepository();
    await tester.pumpWidget(
      GranVolpePlusApp(
        raceRepository: races,
        athleteRepository: athletes,
        participationRepository: participations,
        passageRepository: _MemoryPassageRepository(races, participations),
      ),
    );

    await tester.ensureVisible(find.text('Gestione atleti'));
    await tester.tap(find.text('Gestione atleti'));
    await tester.pumpAndSettle();
    expect(find.text('Nessun atleta trovato.'), findsOneWidget);

    await tester.tap(find.text('Nuovo atleta'));
    await tester.pumpAndSettle();
    await tester.enterText(find.widgetWithText(TextFormField, 'Nome *'), 'Ada');
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Cognome *'),
      'Volpe',
    );
    await tester.ensureVisible(find.byType(TextFormField).last);
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Anno di nascita'),
      '123',
    );
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Squadra / società sportiva'),
      'Atletica Volpe',
    );
    await tester.tap(find.text('Salva atleta'));
    await tester.pumpAndSettle();
    expect(
      find.text('Inserisci un anno composto da quattro cifre.'),
      findsOneWidget,
    );
    expect(find.text('Ada Volpe'), findsNothing);

    await tester.enterText(
      find.widgetWithText(TextFormField, 'Anno di nascita'),
      '${DateTime.now().year + 1}',
    );
    await tester.tap(find.text('Salva atleta'));
    await tester.pumpAndSettle();
    expect(
      find.text('L’anno di nascita non può essere futuro.'),
      findsOneWidget,
    );
    expect(find.text('Ada Volpe'), findsNothing);

    await tester.enterText(
      find.widgetWithText(TextFormField, 'Anno di nascita'),
      '2001',
    );
    await tester.tap(find.text('Salva atleta'));
    await tester.pumpAndSettle();
    expect(find.text('Ada Volpe'), findsOneWidget);
    expect(find.text('Nato nel 2001\nAtletica Volpe'), findsOneWidget);

    await tester.ensureVisible(find.byTooltip('Azioni atleta'));
    await tester.tap(find.byTooltip('Azioni atleta'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Modifica'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Cognome *'),
      'Rossi',
    );
    await tester.ensureVisible(
      find.widgetWithText(TextFormField, 'Anno di nascita'),
    );
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Anno di nascita'),
      '2002',
    );
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Squadra / società sportiva'),
      'Runners Rossi',
    );
    await tester.tap(find.text('Salva atleta'));
    await tester.pumpAndSettle();
    expect(find.text('Ada Rossi'), findsOneWidget);
    expect(find.text('Nato nel 2002\nRunners Rossi'), findsOneWidget);
  });

  testWidgets('race participants can add an existing athlete', (
    WidgetTester tester,
  ) async {
    final athletes = _MemoryAthleteRepository();
    final athlete = await athletes.createAthlete(
      firstName: 'Luca',
      lastName: 'Neri',
    );
    final participations = _MemoryParticipationRepository(athletes);
    await tester.pumpWidget(
      MaterialApp(
        home: RaceParticipantsScreen(
          raceId: 7,
          raceName: 'Gara widget',
          athleteRepository: athletes,
          participationRepository: participations,
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('Aggiungi iscritto'));
    await tester.pumpAndSettle();
    expect(find.text('Luca Neri'), findsOneWidget);
    await tester.tap(find.text('Luca Neri'));
    await tester.pump();
    await tester.enterText(
      find.widgetWithText(TextField, 'Numero pettorale *'),
      '42',
    );
    await tester.pump();
    expect(
      tester
          .widget<FilledButton>(find.widgetWithText(FilledButton, 'Iscrivi'))
          .onPressed,
      isNotNull,
    );
    await tester.tap(find.text('Iscrivi'));
    await tester.pumpAndSettle();

    expect(find.text('Luca Neri'), findsOneWidget);
    expect(find.text('Iscritto'), findsOneWidget);
    expect(find.text('42'), findsOneWidget);
    expect(athlete.id, 1);
  });

  testWidgets('race participants can create and enroll a new athlete', (
    WidgetTester tester,
  ) async {
    final athletes = _MemoryAthleteRepository();
    final participations = _MemoryParticipationRepository(athletes);
    await tester.pumpWidget(
      MaterialApp(
        home: RaceParticipantsScreen(
          raceId: 7,
          raceName: 'Gara widget',
          athleteRepository: athletes,
          participationRepository: participations,
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('Aggiungi iscritto'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Crea nuovo atleta'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Nome *'),
      'Marta',
    );
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Cognome *'),
      'Blu',
    );
    await tester.enterText(
      find.widgetWithText(TextFormField, 'Pettorale *'),
      '73',
    );
    await tester.tap(find.text('Crea e iscrivi'));
    await tester.pumpAndSettle();

    expect(find.text('Marta Blu'), findsOneWidget);
    expect(find.text('73'), findsOneWidget);
    expect(await athletes.searchAthletes('Marta Blu'), hasLength(1));
  });

  testWidgets('manual timing accepts repeated leading-zero bib passages', (
    WidgetTester tester,
  ) async {
    final athletes = _MemoryAthleteRepository();
    final participations = _MemoryParticipationRepository(athletes);
    final races = _MemoryRaceRepository();
    final passages = _MemoryPassageRepository(races, participations);
    final race = await races.createRace(
      const RaceConfiguration(
        name: 'Circuito widget',
        date: null,
        type: RaceType.circuit,
        distanceKm: 2.5,
        mode: RaceMode.distance,
        durationHours: null,
        captureMode: CaptureMode.smartphoneMainCamera,
      ),
    );
    final athlete = await athletes.createAthlete(
      firstName: 'Ada',
      lastName: 'Volpe',
    );
    await participations.registerAthlete(
      raceId: race.id,
      athleteId: athlete.id,
      bibNumber: '007',
    );
    final runningRace = await races.startRace(race.id);

    await tester.pumpWidget(
      MaterialApp(
        home: RaceTimingScreen(
          race: runningRace,
          raceRepository: races,
          participationRepository: participations,
          passageRepository: passages,
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('00:00:00'), findsOneWidget);

    final bibField = find.widgetWithText(TextField, 'Numero pettorale');
    await tester.enterText(bibField, '007');
    await tester.tap(find.byIcon(Icons.add_rounded));
    await tester.pumpAndSettle();
    expect(
      find.textContaining('Passaggio registrato per Ada Volpe'),
      findsOneWidget,
    );
    expect(find.textContaining('#007 · Ada Volpe'), findsOneWidget);
    expect(find.textContaining('Giro 1 · tempo giro:'), findsOneWidget);
    expect(find.textContaining('Tempo gara:'), findsOneWidget);
    expect(find.textContaining('Distanza: 2.50 km'), findsOneWidget);

    await tester.enterText(bibField, '007');
    await tester.tap(find.byIcon(Icons.add_rounded));
    await tester.pumpAndSettle();
    expect(find.textContaining('Giro 2 · tempo giro:'), findsOneWidget);
    expect(find.textContaining('Giri: 2'), findsOneWidget);
    expect(await passages.countActivePassages(race.id), 2);
  });

  testWidgets('single-lap timing distinguishes finish from later passages', (
    WidgetTester tester,
  ) async {
    final athletes = _MemoryAthleteRepository();
    final participations = _MemoryParticipationRepository(athletes);
    final races = _MemoryRaceRepository();
    final passages = _MemoryPassageRepository(races, participations);
    final race = await races.createRace(
      const RaceConfiguration(
        name: 'Gara singolo giro',
        date: null,
        type: RaceType.singleLap,
        distanceKm: 5,
        mode: RaceMode.distance,
        durationHours: null,
        captureMode: CaptureMode.smartphoneMainCamera,
      ),
    );
    final athlete = await athletes.createAthlete(
      firstName: 'Ada',
      lastName: 'Volpe',
    );
    await participations.registerAthlete(
      raceId: race.id,
      athleteId: athlete.id,
      bibNumber: '007',
    );
    final runningRace = await races.startRace(race.id);

    await tester.pumpWidget(
      MaterialApp(
        home: RaceTimingScreen(
          race: runningRace,
          raceRepository: races,
          participationRepository: participations,
          passageRepository: passages,
        ),
      ),
    );
    await tester.pumpAndSettle();

    final bibField = find.widgetWithText(TextField, 'Numero pettorale');
    await tester.enterText(bibField, '007');
    await tester.tap(find.byIcon(Icons.add_rounded));
    await tester.pumpAndSettle();
    expect(find.textContaining('ARRIVO · tempo giro:'), findsOneWidget);

    await tester.enterText(bibField, '007');
    await tester.tap(find.byIcon(Icons.add_rounded));
    await tester.pumpAndSettle();
    expect(find.textContaining('Dopo l’arrivo · intervallo:'), findsOneWidget);
    expect(find.textContaining('ARRIVO · tempo giro:'), findsOneWidget);
    expect(find.textContaining('Distanza: 5.00 km'), findsNWidgets(2));
    expect(find.textContaining('Giri:'), findsNothing);
    expect(await passages.countActivePassages(race.id), 2);
  });

  testWidgets('reassigns a passage with preview, confirmation and audit', (
    WidgetTester tester,
  ) async {
    final athletes = _MemoryAthleteRepository();
    final participations = _MemoryParticipationRepository(athletes);
    final races = _MemoryRaceRepository();
    final passages = _MemoryPassageRepository(races, participations);
    final race = await races.createRace(
      const RaceConfiguration(
        name: 'Circuito riassegnazione',
        date: null,
        type: RaceType.circuit,
        distanceKm: 2.5,
        mode: RaceMode.distance,
        durationHours: null,
        captureMode: CaptureMode.smartphoneMainCamera,
      ),
    );
    final sourceAthlete = await athletes.createAthlete(
      firstName: 'Ada',
      lastName: 'Volpe',
    );
    final targetAthlete = await athletes.createAthlete(
      firstName: 'Luca',
      lastName: 'Neri',
    );
    await participations.registerAthlete(
      raceId: race.id,
      athleteId: sourceAthlete.id,
      bibNumber: '007',
    );
    await participations.registerAthlete(
      raceId: race.id,
      athleteId: targetAthlete.id,
      bibNumber: '7',
    );
    final startedRace = await races.startRace(race.id);
    final start = startedRace.startedAt!;
    await passages.recordPassage(
      raceId: race.id,
      bibNumber: '007',
      capturedAt: start.add(const Duration(minutes: 5)),
    );
    await passages.recordPassage(
      raceId: race.id,
      bibNumber: '7',
      capturedAt: start.add(const Duration(minutes: 3)),
    );
    final finishedRace = await races.finishRace(race.id);

    await tester.pumpWidget(
      MaterialApp(
        home: RaceTimingScreen(
          race: finishedRace,
          raceRepository: races,
          participationRepository: participations,
          passageRepository: passages,
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byTooltip('Azioni passaggio').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Correggi pettorale'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextField, 'Nuovo numero pettorale'),
      '7',
    );
    await tester.pumpAndSettle();
    expect(find.text('Atleta trovato'), findsOneWidget);
    expect(find.text('#7 · Luca Neri'), findsNWidgets(2));

    await tester.tap(find.text('Conferma correzione'));
    await tester.pumpAndSettle();
    expect(
      find.textContaining('Passaggio assegnato a Luca Neri'),
      findsOneWidget,
    );
    expect(find.textContaining('#7 · Luca Neri'), findsNWidgets(2));
    expect(find.textContaining('Giro 1 · tempo giro:'), findsOneWidget);
    expect(find.textContaining('Giro 2 · tempo giro:'), findsOneWidget);

    await tester.tap(find.byTooltip('Azioni passaggio').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Cronologia correzioni'));
    await tester.pumpAndSettle();
    expect(
      find.textContaining('#007 · Ada Volpe → #7 · Luca Neri'),
      findsOneWidget,
    );
    expect(find.textContaining('Corretto il '), findsOneWidget);
  });
}
