import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';

void main() {
  runApp(const LocalHttpsTransportWebCheckApp());
}

class LocalHttpsTransportWebCheckApp extends StatelessWidget {
  const LocalHttpsTransportWebCheckApp({super.key});

  @override
  Widget build(BuildContext context) {
    var status = 'Native transport is unavailable.';
    try {
      connectLocalHttps(
        ipv4Address: '127.0.0.1',
        port: 443,
        certificateSha256: '0' * 64,
      );
      status = 'FAIL: native HTTPS transport was exposed on Web.';
    } on UnsupportedError {
      status = 'PASS: Web selected the unsupported transport stub.';
    }

    return MaterialApp(
      home: Scaffold(body: Center(child: Text(status))),
    );
  }
}
