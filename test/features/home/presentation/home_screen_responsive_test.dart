import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_connection/presentation/capture_pairing_screen.dart';
import 'package:gran_volpe_plus/features/home/presentation/home_screen.dart';

void main() {
  testWidgets('home cards fit a 360x640 viewport with enlarged text', (
    tester,
  ) async {
    await _runAtViewport(tester, const Size(360, 640), () async {
      await tester.pumpWidget(_app(textScale: 1.3));
      expect(find.text('Gestione atleti'), findsOneWidget);
      expect(find.text('Archivio gare'), findsOneWidget);
      expect(find.text('Impostazioni'), findsOneWidget);
      expect(find.text('Connessione dispositivi'), findsOneWidget);
      expect(tester.takeException(), isNull);

      await tester.ensureVisible(find.text('Connessione dispositivi'));
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox());
    });
  });

  testWidgets(
    'home and connection role picker scroll at 320x480 with larger text',
    (tester) async {
      await _runAtViewport(tester, const Size(320, 480), () async {
        await tester.pumpWidget(_app(textScale: 1.5));
        await tester.ensureVisible(find.text('Connessione dispositivi'));
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);

        await tester.tap(find.text('Connessione dispositivi'));
        await tester.pumpAndSettle();
        expect(find.text('Crea sessione e mostra QR'), findsOneWidget);
        expect(find.text('Scansiona QR'), findsOneWidget);
        expect(tester.takeException(), isNull);
        await tester.pumpWidget(const SizedBox());
      });
    },
  );
}

Widget _app({required double textScale}) {
  return MaterialApp(
    home: HomeScreen(
      onOpenCapturePairing: (context) {
        Navigator.of(context).push(
          MaterialPageRoute<void>(builder: (_) => const CapturePairingScreen()),
        );
      },
    ),
    builder: (context, child) => MediaQuery(
      data: MediaQuery.of(context)
          .copyWith(textScaler: TextScaler.linear(textScale)),
      child: child!,
    ),
  );
}

Future<void> _runAtViewport(
  WidgetTester tester,
  Size logicalSize,
  Future<void> Function() body,
) async {
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = logicalSize;
  try {
    await body();
  } finally {
    tester.view.resetPhysicalSize();
    tester.view.resetDevicePixelRatio();
  }
}
