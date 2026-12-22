import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_client.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_http_service.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';

void main() {
  runApp(const CaptureSessionProtocolCheckApp());
}

class CaptureSessionProtocolCheckApp extends StatefulWidget {
  const CaptureSessionProtocolCheckApp({super.key});

  @override
  State<CaptureSessionProtocolCheckApp> createState() =>
      _CaptureSessionProtocolCheckAppState();
}

class _CaptureSessionProtocolCheckAppState
    extends State<CaptureSessionProtocolCheckApp> {
  String _status = 'TLS, pairing, heartbeat and revocation check starting...';

  @override
  void initState() {
    super.initState();
    unawaited(_runCheck());
  }

  Future<void> _runCheck() async {
    CaptureSessionHost? host;
    CaptureSessionClient? client;
    try {
      final started = CaptureSession.start();
      host = await CaptureSessionHost.bind(
        session: started.session,
        ipv4Address: '127.0.0.1',
      );
      client = CaptureSessionClient(
        sessionId: started.session.sessionId,
        pairingToken: started.initialPairingOffer.token,
        transport: connectLocalHttps(
          ipv4Address: host.bindAddress,
          port: host.port,
          certificateSha256: host.certificateSha256,
        ),
      );
      final pairingAttempt = client.pair();
      final wait = Stopwatch()..start();
      while (started.session.pendingPairingRequests.isEmpty &&
          wait.elapsed < const Duration(seconds: 5)) {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      }
      final pending = started.session.pendingPairingRequests.single;
      if (pending.comparisonCode != client.comparisonCode) {
        throw StateError('The pairing comparison code did not match.');
      }
      final approval = await started.session.approvePairingRequest(
        pending.requestId,
      );
      if (approval.failure != null) {
        throw StateError('The local host could not approve the pairing.');
      }
      final pairing = await pairingAttempt;
      await client.sendHeartbeat();
      final sourceIsConnected =
          started.session.sources.single.status ==
          SourceConnectionStatus.connected;
      if (!sourceIsConnected) {
        throw StateError('The source heartbeat was not recorded.');
      }

      final sourceId = pairing.sourceId;
      client.close();
      client = null;
      await host.close();
      final revoked =
          !started.session.isActive && started.session.sources.isEmpty;
      if (!revoked) throw StateError('Local session revocation failed.');

      if (mounted) {
        setState(() {
          _status =
              'PASS\n'
              'HTTPS pinned to ${host!.certificateSha256}\n'
              'Pairing source: $sourceId\n'
              'Heartbeat accepted; session credentials revoked.';
        });
      }
    } on Exception catch (error) {
      client?.close();
      await host?.close();
      if (mounted) setState(() => _status = 'FAIL\n${error.runtimeType}');
    } on Error catch (error) {
      client?.close();
      await host?.close();
      if (mounted) setState(() => _status = 'FAIL\n${error.runtimeType}');
    }
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      home: Scaffold(
        appBar: AppBar(title: const Text('Session protocol check')),
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(24),
            child: SelectableText(_status),
          ),
        ),
      ),
    );
  }
}
