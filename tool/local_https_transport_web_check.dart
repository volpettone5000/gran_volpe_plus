import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_client.dart';

void main() {
  runApp(LocalHttpsTransportWebCheckApp(start: CaptureSession.start()));
}

class LocalHttpsTransportWebCheckApp extends StatelessWidget {
  const LocalHttpsTransportWebCheckApp({required this.start, super.key});

  final CaptureSessionStart start;

  @override
  Widget build(BuildContext context) {
    var status =
        start.session.isActive && start.initialPairingOffer.token.isNotEmpty
        ? 'PASS: session model and secure token are available on Web.'
        : 'FAIL: session model did not initialize.';
    try {
      CaptureSessionClient(
        sessionId: start.session.sessionId,
        pairingToken: start.initialPairingOffer.token,
        transport: connectLocalHttps(
          ipv4Address: '127.0.0.1',
          port: 443,
          certificateSha256: '0' * 64,
        ),
      );
      status = 'FAIL: native HTTPS transport was exposed on Web.';
    } on UnsupportedError {
      status =
          start.session.isActive && start.initialPairingOffer.token.isNotEmpty
          ? 'PASS: Web session/token and native transport boundary verified.'
          : 'FAIL: Web session did not initialize.';
    }

    return MaterialApp(
      home: Scaffold(body: Center(child: Text(status))),
    );
  }
}
