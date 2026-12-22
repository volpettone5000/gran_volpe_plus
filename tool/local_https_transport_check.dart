import 'dart:async';
import 'dart:io';

import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';

void main() {
  runApp(const LocalHttpsTransportCheckApp());
}

class LocalHttpsTransportCheckApp extends StatefulWidget {
  const LocalHttpsTransportCheckApp({super.key});

  @override
  State<LocalHttpsTransportCheckApp> createState() =>
      _LocalHttpsTransportCheckAppState();
}

class _LocalHttpsTransportCheckAppState
    extends State<LocalHttpsTransportCheckApp> {
  final _addressController = TextEditingController();
  LocalHttpsServer? _server;
  String _status = 'Inserisci manualmente l’IPv4 Wi-Fi del dispositivo.';
  bool _busy = false;

  @override
  void dispose() {
    _addressController.dispose();
    final server = _server;
    if (server != null) unawaited(server.close());
    super.dispose();
  }

  Future<void> _startAndProbe() async {
    setState(() {
      _busy = true;
      _status = 'Avvio del server TLS...';
    });
    LocalHttpsServer? server;
    LocalHttpsClient? client;
    try {
      server = await bindLocalHttps(
        ipv4Address: _addressController.text.trim(),
        authorizer: (context) async =>
            context.authorizationHeader == 'Bearer android-transport-check'
            ? const LocalRequestAuthorization.allow()
            : const LocalRequestAuthorization.deny(),
        handler: (request) async => LocalTransportResponse(
          statusCode: HttpStatus.ok,
          headers: const {'content-type': 'text/plain'},
          body: 'android-https-ok'.codeUnits,
        ),
      );
      setState(() {
        _server = server;
        _status =
            'Bound a ${server!.bindAddress}:${server.port}\n'
            'Certificato SAN IP: ${server.certificateSanIps.join(', ')}\n'
            'Fingerprint SHA-256: ${server.certificateSha256}\n'
            'Verifica client in corso...';
      });
      client = connectLocalHttps(
        ipv4Address: server.bindAddress,
        port: server.port,
        certificateSha256: server.certificateSha256,
      );
      final response = await client.send(
        method: 'GET',
        path: '/transport-check',
        headers: const {'authorization': 'Bearer android-transport-check'},
      );
      if (response.statusCode != HttpStatus.ok ||
          String.fromCharCodes(response.body) != 'android-https-ok') {
        throw StateError('The HTTPS local transport probe failed.');
      }
      setState(() {
        _status = 'PASS\n$_status\nHandshake HTTPS e pinning riusciti.';
      });
      client.close();
      client = null;
    } on Object catch (error) {
      client?.close();
      await server?.close();
      if (mounted) {
        setState(() {
          _server = null;
          _status = 'FAIL\n${error.runtimeType}: $error';
        });
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _stop() async {
    final server = _server;
    if (server == null) return;
    await server.close();
    if (mounted) {
      setState(() {
        _server = null;
        _status = 'Server arrestato.';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      home: Scaffold(
        appBar: AppBar(title: const Text('Local HTTPS transport check')),
        body: ListView(
          padding: const EdgeInsets.all(24),
          children: [
            TextField(
              controller: _addressController,
              decoration: const InputDecoration(
                labelText: 'IPv4 Wi-Fi selezionato manualmente',
                hintText: '192.168.1.25',
              ),
              keyboardType: const TextInputType.numberWithOptions(
                decimal: true,
              ),
            ),
            const SizedBox(height: 16),
            FilledButton(
              onPressed: _busy ? null : _startAndProbe,
              child: const Text('Avvia e verifica TLS'),
            ),
            OutlinedButton(
              onPressed: _server == null ? null : _stop,
              child: const Text('Arresta server'),
            ),
            const SizedBox(height: 24),
            SelectableText(_status),
          ],
        ),
      ),
    );
  }
}
