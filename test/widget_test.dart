import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'package:gran_volpe_plus/app.dart';
import 'package:gran_volpe_plus/features/athletes/domain/athlete.dart';
import 'package:gran_volpe_plus/features/athletes/domain/athlete_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';
import 'package:gran_volpe_plus/features/races/domain/race_participation.dart';
import 'package:gran_volpe_plus/features/races/domain/race_participation_repository.dart';
import 'package:gran_volpe_plus/features/races/domain/race_repository.dart';
import 'package:gran_volpe_plus/features/races/presentation/race_participants_screen.dart';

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
  Future<int> countPassages(int raceId) async => 0;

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

Widget _appWithMemoryRepositories() {
  final athletes = _MemoryAthleteRepository();
  return GranVolpePlusApp(
    raceRepository: _MemoryRaceRepository(),
    athleteRepository: athletes,
    participationRepository: _MemoryParticipationRepository(athletes),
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
    expect(find.text('Avvia cronometraggio'), findsOneWidget);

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
    await tester.pumpWidget(
      GranVolpePlusApp(
        raceRepository: _MemoryRaceRepository(),
        athleteRepository: athletes,
        participationRepository: participations,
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
}
