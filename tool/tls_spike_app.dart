import 'package:material_ui/material_ui.dart';

import 'tls_spike.dart';

void main() {
  runApp(const TlsSpikeApp());
}

class TlsSpikeApp extends StatefulWidget {
  const TlsSpikeApp({super.key});

  @override
  State<TlsSpikeApp> createState() => _TlsSpikeAppState();
}

class _TlsSpikeAppState extends State<TlsSpikeApp> {
  late Future<TlsSpikeReport> _probe;

  @override
  void initState() {
    super.initState();
    _probe = runTlsSpike();
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      home: Scaffold(
        appBar: AppBar(title: const Text('TLS/OpenSSL spike')),
        body: FutureBuilder<TlsSpikeReport>(
          future: _probe,
          builder: (context, snapshot) {
            if (snapshot.hasError) {
              return Padding(
                padding: const EdgeInsets.all(24),
                child: SelectableText('FAIL\n${snapshot.error}'),
              );
            }
            if (!snapshot.hasData) {
              return const Center(child: CircularProgressIndicator());
            }

            final report = snapshot.data!;
            return ListView(
              padding: const EdgeInsets.all(24),
              children: [
                Text('OpenSSL: ${report.opensslVersion}'),
                Text('SHA-256 certificate fingerprint: ${report.fingerprint}'),
                Text(
                  'Expected fingerprint accepted: '
                  '${report.expectedCertificateAccepted}',
                ),
                Text(
                  'Wrong fingerprint rejected: '
                  '${report.wrongFingerprintRejected}',
                ),
                Text(
                  'Pin callback for matching certificate: '
                  '${report.expectedPinCallbackInvoked}',
                ),
                Text(
                  'Pin callback for wrong fingerprint: '
                  '${report.wrongPinCallbackInvoked}',
                ),
                const SizedBox(height: 16),
                Text(
                  report.expectedCertificateAccepted &&
                          report.wrongFingerprintRejected &&
                          report.expectedPinCallbackInvoked &&
                          report.wrongPinCallbackInvoked
                      ? 'PASS'
                      : 'FAIL',
                  style: Theme.of(context).textTheme.headlineMedium,
                ),
              ],
            );
          },
        ),
      ),
    );
  }
}
