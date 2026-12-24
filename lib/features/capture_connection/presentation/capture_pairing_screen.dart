import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:mobile_scanner/mobile_scanner.dart';
import 'package:qr_flutter/qr_flutter.dart';
import 'package:wakelock_plus/wakelock_plus.dart';

import '../../capture_media/application/capture_performance_diagnostics.dart';
import '../../capture_media/data/capture_outbox_store.dart';
import '../../capture_media/data/capture_inbox_store.dart';
import '../../capture_media/data/local_camera_capture_source.dart';
import '../../capture_media/data/outbox_capture_archive.dart';
import '../../capture_media/presentation/capture_camera_screen.dart';
import '../application/capture_image_transfer_client.dart';
import '../application/capture_pairing_host_coordinator.dart';
import '../application/capture_session_client.dart';
import '../application/pairing_qr_payload.dart';
import '../data/local_https_transport.dart';
import '../domain/capture_session.dart';

enum _PairingScreenMode { choose, host, client }

typedef HostWakelockToggle = Future<void> Function(bool enabled);

class CapturePairingScreen extends StatefulWidget {
  const CapturePairingScreen({
    super.key,
    this.hostCoordinator,
    this.hostWakelockToggle,
    this.captureInboxStore,
    this.captureOutboxStore,
  });

  final CapturePairingHostCoordinator? hostCoordinator;
  final HostWakelockToggle? hostWakelockToggle;
  final CaptureInboxStore? captureInboxStore;
  final CaptureOutboxStore? captureOutboxStore;

  @override
  State<CapturePairingScreen> createState() => _CapturePairingScreenState();
}

class _CapturePairingScreenState extends State<CapturePairingScreen>
    with WidgetsBindingObserver {
  final _addressController = TextEditingController();
  late final CapturePairingHostCoordinator _host;
  Timer? _hostRefreshTimer;
  PairingOffer? _visibleOffer;
  DateTime? _offerExpiresAt;
  CaptureSessionClient? _client;
  PairingQrPayload? _scannedPayload;
  _PairingScreenMode _mode = _PairingScreenMode.choose;
  SessionClientStatus _clientStatus = SessionClientStatus.notPaired;
  String? _message;
  bool _busy = false;
  bool _scanHandled = false;
  bool _retryableClientError = false;
  bool _hostWakelockEnabled = false;
  String? _previewCaptureId;
  bool _hostPreviewReported = false;

  @override
  void initState() {
    super.initState();
    _host =
        widget.hostCoordinator ??
        createCapturePairingHostCoordinator(
          inboxStore: widget.captureInboxStore,
        );
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) return;
    if (_mode == _PairingScreenMode.host) _refreshHostState();
    _client?.onAppResumed();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _hostRefreshTimer?.cancel();
    _addressController.dispose();
    _client?.close();
    unawaited(_closeHostAndReleaseWakelock());
    super.dispose();
  }

  Future<void> _startHost() async {
    var hostStarted = false;
    var hostUiStarted = false;
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      await _host.start(ipv4Address: _addressController.text.trim());
      hostStarted = true;
      if (!mounted) {
        return;
      }
      await _enableHostWakelock();
      final offer = _host.currentOffer!;
      setState(() {
        _visibleOffer = offer;
        _offerExpiresAt = DateTime.now().add(offer.validFor);
        _mode = _PairingScreenMode.host;
      });
      _hostRefreshTimer = Timer.periodic(
        const Duration(seconds: 1),
        (_) => _refreshHostState(),
      );
      hostUiStarted = true;
    } on CapturePairingHostException catch (error) {
      if (!mounted) return;
      setState(() => _message = error.toString());
    } on ArgumentError catch (error) {
      if (!mounted) return;
      setState(() => _message = error.message.toString());
    } on StateError catch (error) {
      if (!mounted) return;
      setState(() => _message = error.message);
    } on Exception catch (error) {
      if (!mounted) return;
      setState(
        () => _message = 'Avvio host non riuscito (${error.runtimeType}).',
      );
    } finally {
      if (hostStarted && !hostUiStarted) {
        await _closeHostAndReleaseWakelock();
      }
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _enableHostWakelock() async {
    if (defaultTargetPlatform != TargetPlatform.android) return;
    _hostWakelockEnabled = true;
    await _toggleHostWakelock(true);
  }

  Future<void> _releaseHostWakelock() async {
    if (!_hostWakelockEnabled) return;
    await _toggleHostWakelock(false);
    _hostWakelockEnabled = false;
  }

  Future<void> _toggleHostWakelock(bool enabled) {
    final toggle = widget.hostWakelockToggle;
    if (toggle != null) return toggle(enabled);
    return enabled ? WakelockPlus.enable() : WakelockPlus.disable();
  }

  Future<void> _closeHostAndReleaseWakelock() async {
    try {
      await _host.close();
    } finally {
      await _releaseHostWakelock();
    }
  }

  void _refreshHostState() {
    if (!mounted) return;
    final pending = _host.pendingPairingRequests;
    if (pending.isNotEmpty) {
      _visibleOffer = null;
      _offerExpiresAt = null;
    } else if (_offerExpiresAt != null &&
        !DateTime.now().isBefore(_offerExpiresAt!)) {
      _visibleOffer = null;
      _offerExpiresAt = null;
    }
    setState(() {});
  }

  void _createNextOffer() {
    try {
      final offer = _host.createNextOffer();
      setState(() {
        _visibleOffer = offer;
        _offerExpiresAt = DateTime.now().add(offer.validFor);
        _message = null;
      });
    } on StateError catch (error) {
      setState(() => _message = error.message);
    }
  }

  Future<void> _decidePairing(
    PairingRequestSnapshot request, {
    required bool approve,
  }) async {
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      final result = approve
          ? await _host.approve(request.requestId)
          : await _host.reject(request.requestId);
      if (result.failure != null) {
        if (!mounted) return;
        setState(() => _message = 'La richiesta non è più valida.');
        return;
      }
      if (!mounted) return;
      setState(() {
        _visibleOffer = null;
        _offerExpiresAt = null;
        _message = approve
            ? 'Dispositivo approvato.'
            : 'Richiesta rifiutata. Il token è stato consumato.';
      });
    } on StateError catch (error) {
      if (!mounted) return;
      setState(() => _message = error.message);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _stopHost() async {
    _hostRefreshTimer?.cancel();
    String? cleanupError;
    try {
      await _closeHostAndReleaseWakelock();
    } on Exception catch (error) {
      cleanupError = error.runtimeType.toString();
    } finally {
      if (mounted) {
        setState(() {
          _visibleOffer = null;
          _offerExpiresAt = null;
          _mode = _PairingScreenMode.choose;
          _message = cleanupError == null
              ? 'Sessione terminata.'
              : 'Sessione terminata; rilascio risorse non riuscito ($cleanupError).';
        });
      }
    }
  }

  void _onQrDetected(BarcodeCapture capture) {
    if (_scanHandled) return;
    for (final barcode in capture.barcodes) {
      final rawValue = barcode.rawValue;
      if (rawValue == null || rawValue.isEmpty) continue;
      _scanHandled = true;
      try {
        final payload = PairingQrPayload.decode(rawValue);
        setState(() {
          _scannedPayload = payload;
          _message = null;
        });
      } on FormatException catch (error) {
        setState(() => _message = 'QR non valido: ${error.message}');
      }
      return;
    }
  }

  Future<void> _beginPairing() async {
    final payload = _scannedPayload;
    if (payload == null || kIsWeb) return;
    setState(() {
      _busy = true;
      _message = null;
      _retryableClientError = false;
    });
    try {
      final client = CaptureSessionClient(
        sessionId: payload.sessionId,
        pairingToken: payload.pairingToken,
        transport: connectLocalHttps(
          ipv4Address: payload.host,
          port: payload.port,
          certificateSha256: payload.certificateSha256,
        ),
      );
      _client = client;
      setState(() {});
      await _runPairing(client);
    } on ArgumentError catch (error) {
      if (!mounted) return;
      setState(() {
        _message = error.message.toString();
        _retryableClientError = false;
      });
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _retryPairing() async {
    final client = _client;
    if (client == null) return;
    setState(() {
      _busy = true;
      _message = null;
      _retryableClientError = false;
    });
    try {
      await _runPairing(client);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _runPairing(CaptureSessionClient client) async {
    try {
      await client.pair(onStatusChanged: _setClientStatus);
      if (!mounted || !identical(_client, client)) return;
      client.startHeartbeats(onStatusChanged: _setClientStatus);
    } on PairingRejectedException {
      if (!mounted || !identical(_client, client)) return;
      setState(() {
        _message = 'L’host ha rifiutato la richiesta. Scansiona un nuovo QR.';
        _retryableClientError = false;
      });
    } on SessionProtocolException catch (error) {
      if (!mounted || !identical(_client, client)) return;
      if (error.statusCode == 401 ||
          error.statusCode == 409 ||
          error.statusCode == 410) {
        _setClientStatus(SessionClientStatus.pairingExpired);
      }
      setState(() {
        _message = switch (error.statusCode) {
          401 || 410 => 'QR scaduto o non più valido. Scansiona un nuovo QR.',
          409 => 'QR già utilizzato. Chiedi all’host un nuovo QR.',
          _ => 'Errore del protocollo (${error.statusCode}).',
        };
        _retryableClientError = error.statusCode >= 500;
      });
    } on LocalHttpsTransportException catch (error) {
      if (!mounted || !identical(_client, client)) return;
      setState(() {
        _message = error.toString();
        _retryableClientError = true;
      });
    } on FormatException catch (error) {
      if (!mounted || !identical(_client, client)) return;
      setState(() {
        _message = 'Risposta non valida: ${error.message}';
        _retryableClientError = false;
      });
    } on StateError catch (error) {
      if (!mounted || !identical(_client, client)) return;
      setState(() {
        _message = error.message;
        _retryableClientError = false;
      });
    }
  }

  void _setClientStatus(SessionClientStatus status) {
    if (mounted) setState(() => _clientStatus = status);
  }

  void _resetClient() {
    _client?.close();
    setState(() {
      _client = null;
      _scannedPayload = null;
      _clientStatus = SessionClientStatus.notPaired;
      _message = null;
      _scanHandled = false;
      _retryableClientError = false;
    });
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Connessione dispositivi'),
        leading: IconButton(
          tooltip: 'Indietro',
          onPressed: () => Navigator.of(context).maybePop(),
          icon: const Icon(Icons.arrow_back),
        ),
      ),
      body: SafeArea(
        child: switch (_mode) {
          _PairingScreenMode.choose => _buildModePicker(),
          _PairingScreenMode.host => _buildHost(),
          _PairingScreenMode.client => _buildClient(),
        },
      ),
    );
  }

  Widget _buildModePicker() {
    return LayoutBuilder(
      builder: (context, constraints) => SingleChildScrollView(
        child: ConstrainedBox(
          constraints: BoxConstraints(minHeight: constraints.maxHeight),
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 480),
              child: Padding(
                padding: const EdgeInsets.all(24),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Text(
                      'Scegli il ruolo di questo dispositivo',
                      style: Theme.of(context).textTheme.titleLarge,
                      textAlign: TextAlign.center,
                    ),
                    const SizedBox(height: 24),
                    FilledButton.icon(
                      onPressed: () =>
                          setState(() => _mode = _PairingScreenMode.host),
                      icon: const Icon(Icons.qr_code_2),
                      label: const Text('Crea sessione e mostra QR'),
                    ),
                    const SizedBox(height: 12),
                    OutlinedButton.icon(
                      onPressed: () =>
                          setState(() => _mode = _PairingScreenMode.client),
                      icon: const Icon(Icons.qr_code_scanner),
                      label: const Text('Scansiona QR'),
                    ),
                    if (kIsWeb) ...[
                      const SizedBox(height: 20),
                      const Text(
                        'Il pairing HTTPS locale è disponibile solo su Android.',
                        textAlign: TextAlign.center,
                      ),
                    ],
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildHost() {
    if (kIsWeb) {
      return const Center(
        child: Text('Hosting HTTPS locale non supportato sul Web.'),
      );
    }
    if (!_host.isRunning) {
      return _buildHostStart();
    }

    final pending = _host.pendingPairingRequests;
    return ListView(
      padding: const EdgeInsets.all(24),
      children: [
        Text(
          'Host HTTPS attivo',
          style: Theme.of(context).textTheme.titleLarge,
        ),
        const SizedBox(height: 8),
        SelectableText('${_host.bindAddress}:${_host.port}'),
        const SizedBox(height: 20),
        if (pending.isNotEmpty)
          _buildPendingRequest(pending.first)
        else if (_visibleOffer != null && _offerExpiresAt != null)
          _buildVisibleOffer(_visibleOffer!, _offerExpiresAt!)
        else
          FilledButton.icon(
            onPressed: _busy ? null : _createNextOffer,
            icon: const Icon(Icons.qr_code_2),
            label: const Text('Crea QR per un altro dispositivo'),
          ),
        if (_message != null) ...[const SizedBox(height: 16), Text(_message!)],
        if (_host.sources.isNotEmpty) ...[
          const SizedBox(height: 24),
          Text(
            'Dispositivi associati',
            style: Theme.of(context).textTheme.titleMedium,
          ),
          for (final source in _host.sources)
            ListTile(
              contentPadding: EdgeInsets.zero,
              leading: Icon(
                source.status == SourceConnectionStatus.connected
                    ? Icons.link
                    : Icons.link_off,
              ),
              title: Text(source.sourceId),
              subtitle: Text(_sourceStatusText(source.status)),
            ),
        ],
        const SizedBox(height: 24),
        OutlinedButton(
          onPressed: _busy ? null : _stopHost,
          child: const Text('Termina sessione'),
        ),
        const SizedBox(height: 20),
        const CapturePerformancePanel(),
        const SizedBox(height: 20),
        _buildInboxPreview(),
      ],
    );
  }

  Widget _buildInboxPreview() {
    final inbox = widget.captureInboxStore;
    if (inbox == null) {
      return const Text(
        'Archivio inbox non disponibile su questo dispositivo.',
      );
    }
    return FutureBuilder(
      future: inbox.entries(),
      builder: (context, snapshot) {
        if (snapshot.hasError) {
          return Text('Lettura inbox non riuscita: ${snapshot.error}');
        }
        if (!snapshot.hasData) {
          return const LinearProgressIndicator();
        }
        final entries = snapshot.data!;
        final latest = entries.isEmpty ? null : entries.last;
        if (latest?.metadata.captureId.value != _previewCaptureId) {
          _previewCaptureId = latest?.metadata.captureId.value;
          _hostPreviewReported = false;
        }
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              'Fotografie ricevute: ${entries.length}',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 8),
            if (latest == null)
              const Text('Nessuna fotografia ricevuta.')
            else ...[
              Text('Ultima: ${latest.metadata.captureId.value}'),
              const SizedBox(height: 8),
              ClipRRect(
                borderRadius: BorderRadius.circular(12),
                child: SizedBox(
                  height: 240,
                  child: Image.file(
                    latest.file,
                    fit: BoxFit.contain,
                    cacheWidth:
                        (MediaQuery.sizeOf(context).width *
                                MediaQuery.devicePixelRatioOf(context))
                            .round(),
                    cacheHeight: (240 * MediaQuery.devicePixelRatioOf(context))
                        .round(),
                    filterQuality: FilterQuality.medium,
                    frameBuilder: (context, child, frame, loadedSync) {
                      if ((frame != null || loadedSync) &&
                          !_hostPreviewReported) {
                        _hostPreviewReported = true;
                        CapturePerformanceDiagnostics.instance.recordSinceMark(
                          'host_preview_available_ms',
                          'host_persisted',
                        );
                      }
                      return child;
                    },
                    errorBuilder: (_, _, _) => const Center(
                      child: Text('Immagine archiviata non disponibile.'),
                    ),
                  ),
                ),
              ),
            ],
          ],
        );
      },
    );
  }

  Widget _buildHostStart() {
    return Center(
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 480),
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.all(24),
          children: [
            Text(
              'Inserisci l’IPv4 Wi-Fi di questo telefono.',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _addressController,
              decoration: const InputDecoration(
                labelText: 'IPv4 Wi-Fi',
                hintText: '192.168.1.25',
              ),
              keyboardType: const TextInputType.numberWithOptions(
                decimal: true,
              ),
            ),
            const SizedBox(height: 16),
            FilledButton(
              onPressed: _busy ? null : _startHost,
              child: const Text('Avvia sessione host'),
            ),
            if (_message != null) ...[
              const SizedBox(height: 16),
              Text(_message!),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildVisibleOffer(PairingOffer offer, DateTime expiresAt) {
    final address = _host.bindAddress;
    final port = _host.port;
    final fingerprint = _host.certificateSha256;
    if (address == null || port == null || fingerprint == null) {
      return const Text('Endpoint HTTPS non disponibile.');
    }
    final payload = PairingQrPayload(
      host: address,
      port: port,
      sessionId: offer.sessionId,
      pairingToken: offer.token,
      certificateSha256: fingerprint,
    );
    final secondsLeft = expiresAt.difference(DateTime.now()).inSeconds;
    return Column(
      children: [
        const Text('Scansiona questo QR dal dispositivo client.'),
        const SizedBox(height: 12),
        QrImageView(
          data: payload.encode(),
          version: QrVersions.auto,
          size: 260,
          semanticsLabel: 'QR temporaneo per associare un dispositivo',
        ),
        Text('Scade tra $secondsLeft secondi.'),
      ],
    );
  }

  Widget _buildPendingRequest(PairingRequestSnapshot request) {
    final code = request.comparisonCode;
    final formattedCode = '${code.substring(0, 3)} ${code.substring(3)}';
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              'Richiesta di associazione',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 8),
            const Text('Confronta il codice con quello mostrato sul client.'),
            const SizedBox(height: 12),
            SelectableText(
              formattedCode,
              textAlign: TextAlign.center,
              style: Theme.of(context).textTheme.headlineMedium,
            ),
            Text('Scade tra ${request.validFor.inSeconds} secondi.'),
            const SizedBox(height: 12),
            FilledButton(
              onPressed: _busy
                  ? null
                  : () => _decidePairing(request, approve: true),
              child: const Text('Accetta richiesta'),
            ),
            OutlinedButton(
              onPressed: _busy
                  ? null
                  : () => _decidePairing(request, approve: false),
              child: const Text('Rifiuta richiesta'),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildClient() {
    if (kIsWeb) {
      return const Center(
        child: Text('Il pairing HTTPS locale non è supportato sul Web.'),
      );
    }
    final payload = _scannedPayload;
    final client = _client;
    return ListView(
      padding: const EdgeInsets.all(24),
      children: [
        if (payload == null && client == null) ...[
          const Text('Scansiona il QR mostrato dal telefono host.'),
          if (_message != null) ...[const SizedBox(height: 8), Text(_message!)],
          const SizedBox(height: 16),
          SizedBox(
            height: 360,
            child: MobileScanner(
              onDetect: _onQrDetected,
              errorBuilder: (context, error) => Center(
                child: Text(
                  'Fotocamera non disponibile: ${error.errorCode.name}',
                  textAlign: TextAlign.center,
                ),
              ),
            ),
          ),
          if (_message != null)
            OutlinedButton(
              onPressed: () {
                setState(() {
                  _message = null;
                  _scanHandled = false;
                });
              },
              child: const Text('Riprova scansione'),
            ),
        ] else if (payload != null && client == null) ...[
          const Text(
            'Verifica che questo indirizzo appartenga al telefono host.',
          ),
          const SizedBox(height: 8),
          SelectableText('${payload.host}:${payload.port}'),
          if (_message != null) ...[
            const SizedBox(height: 12),
            Text(_message!),
          ],
          const SizedBox(height: 16),
          FilledButton(
            onPressed: _busy ? null : _beginPairing,
            child: const Text('Richiedi associazione'),
          ),
        ] else if (client != null) ...[
          Text(_clientStatusText(_clientStatus)),
          if (_clientStatus == SessionClientStatus.awaitingApproval) ...[
            const SizedBox(height: 12),
            const Text('Confronta questo codice con quello sull’host.'),
            const SizedBox(height: 8),
            Center(
              child: Text(
                '${client.comparisonCode.substring(0, 3)} '
                '${client.comparisonCode.substring(3)}',
                style: Theme.of(context).textTheme.headlineMedium,
              ),
            ),
          ],
          if (_message != null) ...[
            const SizedBox(height: 16),
            Text(_message!),
          ],
          if (_retryableClientError)
            FilledButton(
              onPressed: _busy ? null : _retryPairing,
              child: const Text('Riprova'),
            ),
          if (_clientStatus == SessionClientStatus.connected) ...[
            if (widget.captureOutboxStore != null)
              FilledButton.icon(
                onPressed: _busy ? null : () => _openCameraForTransfer(client),
                icon: const Icon(Icons.camera_alt),
                label: const Text('Scatta e invia una fotografia'),
              ),
            OutlinedButton(
              onPressed: _resetClient,
              child: const Text('Disconnetti'),
            ),
          ],
          if (_clientStatus == SessionClientStatus.pairingRejected ||
              _clientStatus == SessionClientStatus.pairingExpired ||
              _clientStatus == SessionClientStatus.sessionEnded)
            OutlinedButton(
              onPressed: _resetClient,
              child: const Text('Scansiona un nuovo QR'),
            ),
        ] else if (_message != null) ...[
          Text(_message!),
          OutlinedButton(
            onPressed: () {
              setState(() {
                _message = null;
                _scanHandled = false;
              });
            },
            child: const Text('Riprova scansione'),
          ),
        ],
        if (_busy) ...[
          const SizedBox(height: 16),
          const Center(child: CircularProgressIndicator()),
        ],
      ],
    );
  }

  String _clientStatusText(SessionClientStatus status) => switch (status) {
    SessionClientStatus.notPaired => 'Non associato',
    SessionClientStatus.awaitingApproval => 'In attesa di conferma host',
    SessionClientStatus.pairingRejected => 'Richiesta rifiutata',
    SessionClientStatus.pairingExpired => 'Richiesta scaduta',
    SessionClientStatus.paired => 'Associazione approvata',
    SessionClientStatus.connecting => 'Connessione in corso',
    SessionClientStatus.connected => 'Connesso',
    SessionClientStatus.disconnected => 'Disconnesso; riconnessione in corso',
    SessionClientStatus.sessionEnded => 'Sessione terminata',
    SessionClientStatus.stopped => 'Connessione arrestata',
  };

  String _sourceStatusText(SourceConnectionStatus status) => switch (status) {
    SourceConnectionStatus.awaitingHeartbeat => 'In attesa del primo segnale',
    SourceConnectionStatus.connected => 'Connesso',
    SourceConnectionStatus.disconnected => 'Disconnesso',
  };

  Future<void> _openCameraForTransfer(CaptureSessionClient client) async {
    final store = widget.captureOutboxStore;
    final binding = client.transferBinding;
    if (store == null ||
        binding == null ||
        !client.isTransferBindingActive(binding)) {
      return;
    }
    await Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => CaptureCameraScreen(
          sourceFactory: (profile) async {
            final deviceId = await store.getOrCreateDeviceId();
            return LocalCameraCaptureSource(
              deviceId: deviceId,
              metadataFactory: store.createMetadataForFile,
              photoProfile: profile,
            );
          },
          archive: OutboxCaptureArchive(store: store),
          photoFileLookup: store.originalFile,
          transferClient: CaptureImageTransferClient(
            outbox: store,
            session: client,
          ),
          photoProfileStore: store,
        ),
      ),
    );
  }
}
