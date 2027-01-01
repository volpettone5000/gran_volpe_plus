import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_camera/gran_volpe_camera.dart';

class CameraDiagnosticsScreen extends StatefulWidget {
  const CameraDiagnosticsScreen({super.key, this.engine});

  final CameraEngine? engine;

  @override
  State<CameraDiagnosticsScreen> createState() =>
      _CameraDiagnosticsScreenState();
}

class _CameraDiagnosticsScreenState extends State<CameraDiagnosticsScreen> {
  late final CameraEngine _engine;
  final CameraSession _session = CameraSession();
  StreamSubscription<CameraEvent>? _subscription;
  CameraCapabilities? _capabilities;
  CameraEngineInfo? _info;
  CameraEngineStatus? _status;
  CameraOperationResult? _lastOperation;
  String? _error;
  bool _supported = false;
  bool _loading = false;
  Timer? _pollTimer;
  final Stopwatch _uiClock = Stopwatch()..start();
  final List<int> _statusRoundTripsUs = <int>[];
  int _statusPollCount = 0;
  int? _lastPollStartedUs;
  int _statusPollGapTotalUs = 0;

  @override
  void initState() {
    super.initState();
    _engine = widget.engine ?? MethodChannelCameraEngine();
    _subscription = _engine.events.listen(
      (event) {
        _session.ingest(event);
        if (mounted) setState(() {});
      },
      onError: (Object error, StackTrace stack) {
        if (mounted) setState(() => _error = '$error');
      },
    );
    unawaited(_refresh());
    if (!const bool.fromEnvironment('CAMERA_DIAGNOSTICS_DISABLE_DART_POLL')) {
      _pollTimer = Timer.periodic(const Duration(seconds: 1), (_) {
        if (_status?.telemetry['acquisitionActive'] == true) {
          unawaited(_refreshStatus());
        }
      });
    }
  }

  @override
  void dispose() {
    unawaited(_subscription?.cancel());
    _pollTimer?.cancel();
    unawaited(_engine.stop());
    super.dispose();
  }

  Future<void> _refresh() async {
    setState(() => _loading = true);
    try {
      final values = await Future.wait<Object?>([
        _engine.isSupported(),
        _engine.getCapabilities(),
        _engine.getEngineInfo(),
        _engine.getStatus(),
      ]);
      if (!mounted) return;
      setState(() {
        _supported = values[0] == true;
        _capabilities = values[1] as CameraCapabilities?;
        _info = values[2] as CameraEngineInfo?;
        _status = values[3] as CameraEngineStatus?;
        _error = null;
      });
    } catch (error) {
      if (mounted) setState(() => _error = '$error');
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _run(Future<CameraOperationResult> Function() action) async {
    setState(() => _loading = true);
    try {
      final result = await action();
      if (mounted) setState(() => _lastOperation = result);
    } catch (error) {
      if (mounted) setState(() => _error = '$error');
    } finally {
      await _refreshStatus();
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _refreshStatus() async {
    final pollStartedUs = _uiClock.elapsedMicroseconds;
    final previousPollStartedUs = _lastPollStartedUs;
    if (previousPollStartedUs != null) {
      _statusPollGapTotalUs += pollStartedUs - previousPollStartedUs;
    }
    _lastPollStartedUs = pollStartedUs;
    final roundTrip = Stopwatch()..start();
    final value = await _engine.getStatus();
    roundTrip.stop();
    _statusPollCount++;
    if (_statusRoundTripsUs.length >= 512) _statusRoundTripsUs.removeAt(0);
    _statusRoundTripsUs.add(roundTrip.elapsedMicroseconds);
    if (mounted && value != null) setState(() => _status = value);
  }

  Future<CameraOperationResult> _startWithConfiguration(
    CameraConfiguration config,
  ) async {
    final configured = await _engine.configure(config);
    if (configured.status == CameraOperationStatus.error ||
        configured.status == CameraOperationStatus.invalidConfiguration) {
      return configured;
    }
    return _engine.start();
  }

  double _percentileMs(List<int> values, double percentile) {
    if (values.isEmpty) return 0;
    final sorted = List<int>.of(values)..sort();
    return sorted[((sorted.length - 1) * percentile).floor()] / 1000;
  }

  @override
  Widget build(BuildContext context) {
    final config = CameraConfiguration(
      lockAeTargetFps: const bool.fromEnvironment(
        'CAMERA_BENCHMARK_LOCK_AE_30',
      ),
      geometryEveryFrame: const bool.fromEnvironment(
        'CAMERA_BENCHMARK_GEOMETRY_EVERY_FRAME',
        defaultValue: true,
      ),
      usePerformancePreview: const bool.fromEnvironment(
        'CAMERA_BENCHMARK_PERFORMANCE_PREVIEW',
      ),
    );
    return Scaffold(
      appBar: AppBar(
        title: const Text('Diagnostica CameraX'),
        actions: [
          IconButton(
            tooltip: 'APRI CAMERA',
            onPressed: () => _run(_engine.initialize),
            icon: const Icon(Icons.camera_alt_outlined),
          ),
          IconButton(
            tooltip: 'AVVIA',
            onPressed: () => _run(() => _startWithConfiguration(config)),
            icon: const Icon(Icons.play_arrow),
          ),
          IconButton(
            tooltip: 'STOP',
            onPressed: () => _run(_engine.stop),
            icon: const Icon(Icons.stop),
          ),
        ],
      ),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(20),
          children: [
            const Card(
              child: Padding(
                padding: EdgeInsets.all(16),
                child: Text(
                  'Camera reale in modalità diagnostica. Analyzer attivo senza inferenza AI; la simulazione eventi resta separata.',
                ),
              ),
            ),
            _section('Piattaforma e motore', [
              _row(
                'Supporto piattaforma',
                _supported ? 'available' : 'unavailable',
              ),
              _row(
                'Plugin collegato',
                _info?.implementationStatus ?? 'unavailable',
              ),
              _row(
                'Versione di riferimento',
                _info?.referenceEngineVersion ?? 'unavailable',
              ),
              _row('Stato motore', _status?.state ?? 'unavailable'),
              _row('Stato API', _status?.status.name ?? 'unavailable'),
              if (_status?.detail != null) _row('Dettaglio', _status!.detail!),
              if (_capabilities != null) ...[
                _row('API Android', '${_capabilities!.apiLevel}'),
                _row('Camera API minima', '${_capabilities!.minimumCameraApi}'),
                _row('Preview', _capabilities!.preview),
                _row('Inferenza live', _capabilities!.liveDetection),
                _row('Fotografie', _capabilities!.photoCapture),
              ],
              if (_info != null)
                _row(
                  'Capacità dichiarate',
                  '${_info!.detectorsDeclared.join(', ')} · ${_info!.trackersDeclared.join(', ')}',
                ),
            ]),
            _section('Configurazione richiesta', [
              _row('Detector', config.detector),
              _row('Tracking', config.tracking),
              _row(
                'Camera target',
                '${config.requestedWidth}×${config.requestedHeight} @ ${config.requestedFps} FPS',
              ),
              _row(
                'Applicata al motore',
                _status?.telemetry['origin'] == 'REAL' ? 'REAL' : 'in attesa',
              ),
            ]),
            if (defaultTargetPlatform == TargetPlatform.android) ...[
              const SizedBox(height: 8),
              const Text('CAMERA REALE · PreviewView CameraX'),
              const SizedBox(height: 8),
              ClipRRect(
                borderRadius: BorderRadius.circular(12),
                child: const SizedBox(
                  height: 260,
                  width: double.infinity,
                  child: AndroidView(viewType: 'com.granvolpe.camera/preview'),
                ),
              ),
              _section('Acquisizione reale', [
                _row(
                  'Stato acquisizione',
                  _status?.telemetry['acquisitionActive'] == true
                      ? 'ATTIVA'
                      : 'FERMA',
                ),
                _row('Sessione', '${_status?.telemetry['sessionId'] ?? '—'}'),
                _row(
                  'Dimensione PreviewView',
                  '${_status?.telemetry['width'] ?? 0}×${_status?.telemetry['height'] ?? 0}',
                ),
                _row(
                  'FPS medio analyzer',
                  (_status?.telemetry['fps'] as num?)?.toStringAsFixed(1) ??
                      '0.0',
                ),
                _row(
                  'FPS callback / sensore',
                  '${(_status?.telemetry['fps'] as num?)?.toStringAsFixed(2) ?? '0.00'} / ${(_status?.telemetry['performance'] as Map?)?['sensorThroughputFps']?.toStringAsFixed(2) ?? '0.00'}',
                ),
                _row(
                  'Durata effettiva / CaptureResult',
                  '${(_status?.telemetry['performance'] as Map?)?['effectiveDurationMs']?.toStringAsFixed(1) ?? '0.0'} ms / ${(_status?.telemetry['performance'] as Map?)?['captureResults'] ?? 0}',
                ),
                _row(
                  'AE osservato / esposizione ns',
                  '${(_status?.telemetry['performance'] as Map?)?['observedAeRange'] ?? 'non osservato'} / ${(_status?.telemetry['performance'] as Map?)?['exposureTimeNs'] ?? 'n/d'}',
                ),
                _row(
                  'Sensore intervallo ms P50/P95/P99',
                  '${((_status?.telemetry['performance'] as Map?)?['sensorIntervals'] as Map?)?['p50Ms']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['sensorIntervals'] as Map?)?['p95Ms']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['sensorIntervals'] as Map?)?['p99Ms']?.toStringAsFixed(2) ?? '0.00'}',
                ),
                _row(
                  'Callback intervallo ms P50/P95/P99',
                  '${((_status?.telemetry['performance'] as Map?)?['callbackIntervals'] as Map?)?['p50Ms']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['callbackIntervals'] as Map?)?['p95Ms']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['callbackIntervals'] as Map?)?['p99Ms']?.toStringAsFixed(2) ?? '0.00'}',
                ),
                _row(
                  'Analyzer ms mean/P95',
                  '${((_status?.telemetry['performance'] as Map?)?['analyzerDuration'] as Map?)?['meanMs']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['analyzerDuration'] as Map?)?['p95Ms']?.toStringAsFixed(2) ?? '0.00'}',
                ),
                _row(
                  'Geometria ms mean/P95',
                  '${((_status?.telemetry['performance'] as Map?)?['geometryDuration'] as Map?)?['meanMs']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['geometryDuration'] as Map?)?['p95Ms']?.toStringAsFixed(2) ?? '0.00'} (${(_status?.telemetry['performance'] as Map?)?['geometryProcessed'] ?? 0}/${(_status?.telemetry['performance'] as Map?)?['geometrySkipped'] ?? 0})',
                ),
                _row(
                  'ImageProxy hold / close P95 ms',
                  '${((_status?.telemetry['performance'] as Map?)?['proxyHold'] as Map?)?['p95Ms']?.toStringAsFixed(2) ?? '0.00'} / ${((_status?.telemetry['performance'] as Map?)?['proxyClose'] as Map?)?['p95Ms']?.toStringAsFixed(2) ?? '0.00'}',
                ),
                _row(
                  'Kotlin→Dart RTT P95 / poll UI',
                  '${_percentileMs(_statusRoundTripsUs, .95).toStringAsFixed(2)} ms / $_statusPollCount (${_statusPollCount > 1 ? (_statusPollGapTotalUs / (_statusPollCount - 1) / 1000).toStringAsFixed(0) : 'n/d'} ms)',
                ),
                _row(
                  'CaptureResult / camera ID / preview',
                  '${(_status?.telemetry['performance'] as Map?)?['captureResultCount'] ?? 0} / ${(_status?.telemetry['performance'] as Map?)?['cameraId'] ?? 'n/d'} / ${(_status?.telemetry['performance'] as Map?)?['previewImplementation'] ?? 'n/d'}',
                ),
                _row(
                  'Frame ricevuti / elaborati',
                  '${_status?.telemetry['framesReceived'] ?? 0} / ${_status?.telemetry['framesProcessed'] ?? 0}',
                ),
                _row(
                  'Callback ignorate / chiuse',
                  '${_status?.telemetry['framesDiscarded'] ?? 0} / ${_status?.telemetry['framesClosed'] ?? 0}',
                ),
                _row(
                  'Timestamp sensore ns',
                  '${_status?.telemetry['sensorTimestampNs'] ?? 'non disponibile'}',
                ),
                _row('Salute', '${_status?.telemetry['health'] ?? 'STOPPED'}'),
                if (_status?.telemetry['geometry'] case final Map geometry)
                  _row(
                    'Preview → ImageProxy matrix',
                    '${geometry['previewToImageTransformMatrix'] ?? 'in attesa del primo frame'}',
                  ),
              ]),
            ],
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                OutlinedButton.icon(
                  onPressed: _loading ? null : _refresh,
                  icon: const Icon(Icons.refresh),
                  label: const Text('Aggiorna stato'),
                ),
                OutlinedButton(
                  onPressed: _loading ? null : () => _run(_engine.initialize),
                  child: const Text('APRI CAMERA'),
                ),
                OutlinedButton(
                  onPressed: _loading
                      ? null
                      : () => _run(() => _engine.configure(config)),
                  child: const Text('CONFIGURA'),
                ),
                OutlinedButton(
                  onPressed: _loading
                      ? null
                      : () => _run(() => _startWithConfiguration(config)),
                  child: const Text('AVVIA'),
                ),
                OutlinedButton(
                  onPressed: _loading ? null : () => _run(_engine.stop),
                  child: const Text('STOP'),
                ),
                if (kDebugMode && _engine is MethodChannelCameraEngine)
                  FilledButton.icon(
                    onPressed: _loading
                        ? null
                        : () => _run(_engine.emitSimulatedDiagnosticEvent),
                    icon: const Icon(Icons.science_outlined),
                    label: const Text('Evento Kotlin simulato'),
                  ),
                _row(
                  'Callback obsolete',
                  '${_status?.telemetry['staleCallbacks'] ?? 0}',
                ),
                if (kDebugMode &&
                    _session.crossings.isNotEmpty &&
                    _engine is MethodChannelCameraEngine)
                  OutlinedButton(
                    onPressed: _loading
                        ? null
                        : () => _run(
                            () => _engine.emitSimulatedPhotoAvailable(
                              _session.crossings.last.eventId,
                            ),
                          ),
                    child: const Text('Aggiungi foto simulata'),
                  ),
              ],
            ),
            if (_lastOperation != null)
              _section('Ultima operazione', [
                _row('Esito', _lastOperation!.status.name),
                if (_lastOperation!.operation != null)
                  _row('Operazione', _lastOperation!.operation!),
                if (_lastOperation!.message != null)
                  _row('Messaggio', _lastOperation!.message!),
              ]),
            if (_error != null)
              _section('Errore', [
                Text(_error!, style: const TextStyle(color: Colors.red)),
              ]),
            _section(
              'Eventi crossing ricevuti (${_session.crossings.length})',
              [
                if (_session.crossings.isEmpty)
                  const Text('Nessun evento ricevuto.'),
                for (final event in _session.crossings.reversed)
                  _crossingCard(event),
              ],
            ),
            if (_loading) const LinearProgressIndicator(),
          ],
        ),
      ),
    );
  }

  Widget _crossingCard(CameraCrossingEvent event) => Card(
    child: Padding(
      padding: const EdgeInsets.all(12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            '${event.origin.name.toUpperCase()} · ${event.eventId}',
            style: Theme.of(context).textTheme.titleSmall,
          ),
          _row('Clock domain', event.clockDomain),
          _row('Timestamp sorgente (ns)', event.sourceTimestampNs.toString()),
          _row(
            'UTC stimato',
            event.estimatedUtcEpochMs?.toString() ?? 'non convertito',
          ),
          _row('Verso', event.geometricDirection),
          _row('Tracking / detector', '${event.tracking} / ${event.detector}'),
          _row(
            'Foto',
            '${event.photoAvailability} · ${event.photoReferences.length}',
          ),
          if (event.uncertaintyReason != null)
            _row('Nota', event.uncertaintyReason!),
        ],
      ),
    ),
  );

  Widget _section(String title, List<Widget> children) => Card(
    margin: const EdgeInsets.symmetric(vertical: 8),
    child: Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(title, style: Theme.of(context).textTheme.titleMedium),
          const SizedBox(height: 8),
          ...children,
        ],
      ),
    ),
  );

  Widget _row(String label, String value) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 3),
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        SizedBox(width: 170, child: Text(label)),
        Expanded(child: SelectableText(value)),
      ],
    ),
  );
}
