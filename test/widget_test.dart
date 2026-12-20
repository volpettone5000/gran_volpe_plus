import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'package:gran_volpe_plus/app.dart';

void main() {
  testWidgets('home displays the main sections with Material 3', (
    WidgetTester tester,
  ) async {
    await tester.pumpWidget(const GranVolpePlusApp());

    final app = tester.widget<MaterialApp>(find.byType(MaterialApp));
    expect(app.theme!.useMaterial3, isTrue);
    expect(find.text('GRAN VOLPE PLUS'), findsOneWidget);
    expect(find.text('by VolpeLabs'), findsOneWidget);
    expect(find.text('Nuova gara'), findsOneWidget);
    expect(find.text('Gestione atleti'), findsOneWidget);
    expect(find.text('Archivio gare'), findsOneWidget);
    expect(find.text('Impostazioni'), findsOneWidget);
  });
}
