import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'package:gran_volpe_plus/app.dart';
import 'package:gran_volpe_plus/features/races/domain/race.dart';
import 'package:gran_volpe_plus/features/races/domain/race_configuration.dart';
import 'package:gran_volpe_plus/features/races/domain/race_repository.dart';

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

void main() {
  testWidgets('home displays the main sections with Material 3', (
    WidgetTester tester,
  ) async {
    await tester.pumpWidget(
      GranVolpePlusApp(raceRepository: _MemoryRaceRepository()),
    );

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
    await tester.pumpWidget(
      GranVolpePlusApp(raceRepository: _MemoryRaceRepository()),
    );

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
}
