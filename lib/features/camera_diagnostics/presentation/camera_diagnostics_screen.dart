import 'dart:async';
import 'dart:math' as math;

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
  bool _aiEnabled = true;
  String _tracking = 'H';
  CameraPoint _lineA = const CameraPoint(.15, .78);
  CameraPoint _lineB = const CameraPoint(.85, .78);
  int _validSide = 1;
  int? _dragHandle;
  Offset? _dragOrigin;
  CameraPoint? _lineAAtDrag;
  CameraPoint? _lineBAtDrag;

  @override
  void initState() {
    super.initState();
    _engine = widget.engine ?? MethodChannelCameraEngine();
    _subscription = _engine.events.listen(
      (event) {
        if (event is CameraCrossingEvent &&
            _status?.telemetry['sessionId'] != event.sessionId) {
          return;
        }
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
      final telemetry =
          (values[3] as CameraEngineStatus?)?.telemetry ??
          const <String, Object?>{};
      CameraPoint readPoint(Object? value, CameraPoint fallback) {
        if (value is! Map) return fallback;
        return CameraPoint(
          (value['x'] as num?)?.toDouble() ?? fallback.x,
          (value['y'] as num?)?.toDouble() ?? fallback.y,
        );
      }

      setState(() {
        _supported = values[0] == true;
        _capabilities = values[1] as CameraCapabilities?;
        _info = values[2] as CameraEngineInfo?;
        _status = values[3] as CameraEngineStatus?;
        _aiEnabled = telemetry['aiEnabled'] as bool? ?? _aiEnabled;
        _tracking = telemetry['aiTracking'] as String? ?? _tracking;
        _lineA = readPoint(telemetry['lineA'], _lineA);
        _lineB = readPoint(telemetry['lineB'], _lineB);
        _validSide = telemetry['validSide'] as int? ?? _validSide;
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
    _session.clear();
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
      aiEnabled: _aiEnabled,
      tracking: _tracking,
      lineA: _lineA,
      lineB: _lineB,
      validSide: _validSide,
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
                child: SizedBox(
                  height: 260,
                  width: double.infinity,
                  child: LayoutBuilder(
                    builder: (context, constraints) {
                      final active =
                          _status?.telemetry['acquisitionActive'] == true;
                      return Stack(
                        children: [
                          const Positioned.fill(
                            child: AndroidView(
                              viewType: 'com.granvolpe.camera/preview',
                            ),
                          ),
                          Positioned.fill(
                            child: GestureDetector(
                              onPanStart: active
                                  ? null
                                  : (details) => _beginLineDrag(
                                      details.localPosition,
                                      constraints.biggest,
                                    ),
                              onPanUpdate: active
                                  ? null
                                  : (details) => _updateLineDrag(
                                      details.localPosition,
                                      constraints.biggest,
                                    ),
                              onPanEnd: active
                                  ? null
                                  : (_) => setState(() {
                                      _dragHandle = null;
                                      _dragOrigin = null;
                                    }),
                              child: CustomPaint(
                                painter: _FinishLinePainter(
                                  _lineA,
                                  _lineB,
                                  _validSide,
                                ),
                              ),
                            ),
                          ),
                        ],
                      );
                    },
                  ),
                ),
              ),
              Wrap(
                spacing: 8,
                runSpacing: 4,
                children: [
                  FilterChip(
                    label: const Text('AI ON'),
                    selected: _aiEnabled,
                    onSelected: _status?.telemetry['acquisitionActive'] == true
                        ? null
                        : (value) => setState(() => _aiEnabled = value),
                  ),
                  DropdownButton<String>(
                    value: _tracking,
                    items: const [
                      DropdownMenuItem(
                        value: 'STANDARD',
                        child: Text('STANDARD'),
                      ),
                      DropdownMenuItem(value: 'H', child: Text('H')),
                    ],
                    onChanged: _status?.telemetry['acquisitionActive'] == true
                        ? null
                        : (value) => setState(() => _tracking = value ?? 'H'),
                  ),
                  OutlinedButton(
                    onPressed: _status?.telemetry['acquisitionActive'] == true
                        ? null
                        : () => setState(() => _validSide = -_validSide),
                    child: const Text('INVERTI'),
                  ),
                  OutlinedButton(
                    onPressed: _status?.telemetry['acquisitionActive'] == true
                        ? null
                        : () => setState(() {
                            _lineA = const CameraPoint(.15, .78);
                            _lineB = const CameraPoint(.85, .78);
                            _validSide = 1;
                          }),
                    child: const Text('RIPRISTINA'),
                  ),
                ],
              ),
              _section('Acquisizione reale', [
                _row('AI · EfficientDet Lite0 INT8', _aiEnabled ? 'ON' : 'OFF'),
                _row('Scheduler / richieste', 'latest-frame C · 15/s'),
                _row(
                  'Inference/s · latency mean/P50/P95/P99',
                  '${_status?.telemetry['aiInferenceFps'] ?? 0} · ${_status?.telemetry['aiLatencyMeanMs'] ?? 0} / ${_status?.telemetry['aiLatencyP50Ms'] ?? 0} / ${_status?.telemetry['aiLatencyP95Ms'] ?? 0} / ${_status?.telemetry['aiLatencyP99Ms'] ?? 0} ms',
                ),
                _row(
                  'Tracce / attraversamenti / incerti',
                  '${_status?.telemetry['aiActiveTracks'] ?? 0} / ${_status?.telemetry['aiCrossings'] ?? 0} / ${_status?.telemetry['aiUncertain'] ?? 0}',
                ),
                _row(
                  'Frame AI sostituiti / salute AI',
                  '${_status?.telemetry['aiPendingReplacements'] ?? 0} / ${_status?.telemetry['aiHealth'] ?? 'STOPPED'}',
                ),
                _row(
                  'Preprocess medio / PSS / thermal status',
                  '${_status?.telemetry['aiPreprocessMeanMs'] ?? 0} ms / ${_status?.telemetry['memoryPssKb'] ?? 0} KB / ${_status?.telemetry['thermalStatus'] ?? -1}',
                ),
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

  void _beginLineDrag(Offset point, Size size) {
    final a = Offset(_lineA.x * size.width, _lineA.y * size.height);
    final b = Offset(_lineB.x * size.width, _lineB.y * size.height);
    final da = (point - a).distance, db = (point - b).distance;
    final segmentDistance = _distanceToSegment(point, a, b);
    setState(() {
      _dragHandle = da < 28
          ? 0
          : (db < 28 ? 1 : (segmentDistance < 24 ? 2 : null));
      _dragOrigin = point;
      _lineAAtDrag = _lineA;
      _lineBAtDrag = _lineB;
    });
  }

  void _updateLineDrag(Offset point, Size size) {
    if (_dragHandle == null ||
        _dragOrigin == null ||
        _lineAAtDrag == null ||
        _lineBAtDrag == null) {
      return;
    }
    final p = CameraPoint(
      (point.dx / size.width).clamp(0, 1),
      (point.dy / size.height).clamp(0, 1),
    );
    setState(() {
      if (_dragHandle == 0) {
        _lineA = p;
      } else if (_dragHandle == 1) {
        _lineB = p;
      } else {
        final dx = (point.dx - _dragOrigin!.dx) / size.width;
        final dy = (point.dy - _dragOrigin!.dy) / size.height;
        _lineA = CameraPoint(
          (_lineAAtDrag!.x + dx).clamp(0, 1),
          (_lineAAtDrag!.y + dy).clamp(0, 1),
        );
        _lineB = CameraPoint(
          (_lineBAtDrag!.x + dx).clamp(0, 1),
          (_lineBAtDrag!.y + dy).clamp(0, 1),
        );
      }
    });
  }

  double _distanceToSegment(Offset p, Offset a, Offset b) {
    final ab = b - a;
    final t =
        (((p - a).dx * ab.dx + (p - a).dy * ab.dy) /
                (ab.dx * ab.dx + ab.dy * ab.dy))
            .clamp(0, 1)
            .toDouble();
    return (p - (a + ab * t)).distance;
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
            'Istante attraversamento sensore (ns)',
            event.crossingTimestampNs?.toString() ?? 'n/d',
          ),
          _row(
            'Istante conferma sensore (ns)',
            event.confirmationSensorTimestampNs?.toString() ?? 'n/d',
          ),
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

class _FinishLinePainter extends CustomPainter {
  const _FinishLinePainter(this.a, this.b, this.validSide);
  final CameraPoint a, b;
  final int validSide;

  @override
  void paint(Canvas canvas, Size size) {
    final p1 = Offset(a.x * size.width, a.y * size.height);
    final p2 = Offset(b.x * size.width, b.y * size.height);
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 4
      ..color = const Color(0xff00e5ff);
    canvas.drawLine(p1, p2, paint);
    for (final p in [p1, p2]) {
      canvas.drawCircle(
        p,
        14,
        Paint()..color = Colors.black.withValues(alpha: .75),
      );
      canvas.drawCircle(p, 10, Paint()..color = Colors.amber);
    }
    final center = Offset((p1.dx + p2.dx) / 2, (p1.dy + p2.dy) / 2);
    final dx = p2.dx - p1.dx, dy = p2.dy - p1.dy;
    final norm = math.sqrt(dx * dx + dy * dy);
    if (norm > 0) {
      final nx = -dy / norm * validSide, ny = dx / norm * validSide;
      final tip = center + Offset(nx * 28, ny * 28);
      final base = center - Offset(nx * 7, ny * 7);
      final path = Path()
        ..moveTo(tip.dx, tip.dy)
        ..lineTo(base.dx - dy / norm * 9, base.dy + dx / norm * 9)
        ..lineTo(base.dx + dy / norm * 9, base.dy - dx / norm * 9)
        ..close();
      canvas.drawPath(path, Paint()..color = Colors.greenAccent);
      final text = TextPainter(
        text: TextSpan(
          text: validSide > 0
              ? 'PROVENIENZA  →  ARRIVO'
              : 'ARRIVO  ←  PROVENIENZA',
          style: const TextStyle(
            color: Colors.white,
            fontSize: 11,
            fontWeight: FontWeight.bold,
            shadows: [Shadow(color: Colors.black, blurRadius: 4)],
          ),
        ),
        textDirection: TextDirection.ltr,
      )..layout(maxWidth: size.width);
      text.paint(canvas, Offset(8, 8));
    }
  }

  @override
  bool shouldRepaint(_FinishLinePainter old) =>
      old.a.x != a.x ||
      old.a.y != a.y ||
      old.b.x != b.x ||
      old.b.y != b.y ||
      old.validSide != validSide;
}
