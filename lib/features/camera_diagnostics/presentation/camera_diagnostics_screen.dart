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
  }

  @override
  void dispose() {
    unawaited(_subscription?.cancel());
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
      if (mounted) setState(() => _loading = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final config = const CameraConfiguration();
    return Scaffold(
      appBar: AppBar(title: const Text('Diagnostica Camera Lab')),
      body: ListView(
        padding: const EdgeInsets.all(20),
        children: [
          const Card(
            child: Padding(
              padding: EdgeInsets.all(16),
              child: Text(
                'Bridge diagnostico. Preview, inferenza live, fotografie e cronometraggio non sono collegati. Gli eventi generati qui sono marcati SIMULATED.',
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
            _row('Applicata al motore', 'NOT_IMPLEMENTED'),
          ]),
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
                child: const Text('initialize'),
              ),
              OutlinedButton(
                onPressed: _loading
                    ? null
                    : () => _run(() => _engine.configure(config)),
                child: const Text('configure'),
              ),
              OutlinedButton(
                onPressed: _loading ? null : () => _run(_engine.start),
                child: const Text('start'),
              ),
              OutlinedButton(
                onPressed: _loading ? null : () => _run(_engine.stop),
                child: const Text('stop'),
              ),
              if (kDebugMode && _engine is MethodChannelCameraEngine)
                FilledButton.icon(
                  onPressed: _loading
                      ? null
                      : () => _run(_engine.emitSimulatedDiagnosticEvent),
                  icon: const Icon(Icons.science_outlined),
                  label: const Text('Evento Kotlin simulato'),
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
          _section('Eventi crossing ricevuti (${_session.crossings.length})', [
            if (_session.crossings.isEmpty)
              const Text('Nessun evento ricevuto.'),
            for (final event in _session.crossings.reversed)
              _crossingCard(event),
          ]),
          if (_loading) const LinearProgressIndicator(),
        ],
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
