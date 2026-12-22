import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_pairing_host_contract.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';
import 'package:gran_volpe_plus/features/capture_connection/presentation/capture_pairing_screen.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('CapturePairingScreen host wakelock', () {
    testWidgets('enables only after host starts and releases on stop', (
      tester,
    ) async {
      await _withAndroidTarget(() async {
        final toggles = <bool>[];
        final host = _FakeHostCoordinator();
        await tester.pumpWidget(
          MaterialApp(
            home: CapturePairingScreen(
              hostCoordinator: host,
              hostWakelockToggle: (enabled) async => toggles.add(enabled),
            ),
          ),
        );

        await _startHost(tester);
        expect(toggles, [true]);
        expect(host.isRunning, isTrue);
        expect(find.text('Host HTTPS attivo'), findsOneWidget);

        await tester.tap(find.text('Termina sessione'));
        await tester.pumpAndSettle();

        expect(toggles, [true, false]);
        expect(host.isRunning, isFalse);
        expect(find.text('Crea sessione e mostra QR'), findsOneWidget);
      });
    });

    testWidgets('releases wakelock when the host screen is disposed', (
      tester,
    ) async {
      await _withAndroidTarget(() async {
        final toggles = <bool>[];
        final host = _FakeHostCoordinator();
        await tester.pumpWidget(
          MaterialApp(
            home: CapturePairingScreen(
              hostCoordinator: host,
              hostWakelockToggle: (enabled) async => toggles.add(enabled),
            ),
          ),
        );
        await _startHost(tester);
        expect(toggles, [true]);

        await tester.pumpWidget(const SizedBox());
        await tester.pump();

        expect(toggles, [true, false]);
        expect(host.isRunning, isFalse);
      });
    });

    testWidgets('does not enable wakelock when host startup fails', (
      tester,
    ) async {
      await _withAndroidTarget(() async {
        final toggles = <bool>[];
        final host = _FakeHostCoordinator(
          startError: StateError('bind failed'),
        );
        await tester.pumpWidget(
          MaterialApp(
            home: CapturePairingScreen(
              hostCoordinator: host,
              hostWakelockToggle: (enabled) async => toggles.add(enabled),
            ),
          ),
        );

        await tester.tap(find.text('Crea sessione e mostra QR'));
        await tester.pump();
        await tester.tap(find.text('Avvia sessione host'));
        await tester.pump();
        await tester.pump();

        expect(toggles, isEmpty);
        expect(host.isRunning, isFalse);
        expect(find.text('bind failed'), findsOneWidget);
      });
    });

    testWidgets('closes host and releases wakelock if enabling fails', (
      tester,
    ) async {
      await _withAndroidTarget(() async {
        final toggles = <bool>[];
        final host = _FakeHostCoordinator();
        await tester.pumpWidget(
          MaterialApp(
            home: CapturePairingScreen(
              hostCoordinator: host,
              hostWakelockToggle: (enabled) async {
                toggles.add(enabled);
                if (enabled) throw StateError('wakelock failed');
              },
            ),
          ),
        );

        await _startHost(tester);
        await tester.pump();

        expect(toggles, [true, false]);
        expect(host.isRunning, isFalse);
        expect(find.textContaining('wakelock failed'), findsOneWidget);
      });
    });
  });
}

Future<void> _withAndroidTarget(Future<void> Function() callback) async {
  debugDefaultTargetPlatformOverride = TargetPlatform.android;
  try {
    await callback();
  } finally {
    debugDefaultTargetPlatformOverride = null;
  }
}

Future<void> _startHost(WidgetTester tester) async {
  await tester.tap(find.text('Crea sessione e mostra QR'));
  await tester.pump();
  await tester.enterText(find.byType(TextField), '192.168.1.25');
  await tester.tap(find.text('Avvia sessione host'));
  await tester.pump();
  await tester.pump();
}

class _FakeHostCoordinator implements CapturePairingHostCoordinator {
  _FakeHostCoordinator({this.startError});

  final Object? startError;
  CaptureSession? _session;
  PairingOffer? _offer;
  bool _isRunning = false;

  @override
  String? get bindAddress => _isRunning ? '192.168.1.25' : null;

  @override
  String? get certificateSha256 =>
      _isRunning ? List.filled(64, 'a').join() : null;

  @override
  PairingOffer? get currentOffer => _offer;

  @override
  bool get isRunning => _isRunning;

  @override
  List<PairingRequestSnapshot> get pendingPairingRequests => const [];

  @override
  int? get port => _isRunning ? 44321 : null;

  @override
  List<SourceSnapshot> get sources => _session?.sources ?? const [];

  @override
  Future<void> start({required String ipv4Address}) async {
    final error = startError;
    if (error != null) throw error;
    final started = CaptureSession.start();
    _session = started.session;
    _offer = started.initialPairingOffer;
    _isRunning = true;
  }

  @override
  PairingOffer createNextOffer() {
    final offer = _session!.createPairingOffer();
    _offer = offer;
    return offer;
  }

  @override
  Future<PairingRequestOutcome> approve(String requestId) =>
      _session!.approvePairingRequest(requestId);

  @override
  Future<PairingRequestOutcome> reject(String requestId) =>
      _session!.rejectPairingRequest(requestId);

  @override
  Future<void> close() async {
    _isRunning = false;
    _offer = null;
    await _session?.terminate();
    _session = null;
  }
}
