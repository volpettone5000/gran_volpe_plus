import 'dart:async';
import 'dart:io';

import 'package:camera/camera.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:path_provider/path_provider.dart';
import 'package:permission_handler/permission_handler.dart';

import 'frame_codec.dart';
import 'frame_ring_buffer.dart';
import 'serial_camera_operations.dart';
import 'stream_statistics.dart';

enum SpikeMode { stream, luminance, buffer, extraction }

extension on SpikeMode {
  String get label => switch (this) {
    SpikeMode.stream => 'A · Stream puro',
    SpikeMode.luminance => 'B · Luminanza Y',
    SpikeMode.buffer => 'C · Buffer circolare',
    SpikeMode.extraction => 'D · Estrazione JPEG',
  };
}

class StreamSpikeScreen extends StatefulWidget {
  const StreamSpikeScreen({super.key});

  @override
  State<StreamSpikeScreen> createState() => _StreamSpikeScreenState();
}

class _StreamSpikeScreenState extends State<StreamSpikeScreen>
    with WidgetsBindingObserver {
  final Stopwatch _clock = Stopwatch();
  final StreamStatistics _stats = StreamStatistics();
  CameraController? _controller;
  FrameRingBuffer? _ring;
  Timer? _refresh;
  SpikeMode _mode = SpikeMode.stream;
  ResolutionPreset _resolution = ResolutionPreset.high;
  ImageFormatGroup _format = ImageFormatGroup.yuv420;
  int _bufferDurationMs = 1000;
  int _memoryLimitMiB = 64;
  int _extractOffsetMs = 0;
  double _roiPercent = 40;
  bool _running = false;
  bool _busy = false;
  bool _extracting = false;
  bool _wantedRunning = false;
  bool _disposed = false;
  String? _error;
  String _frameInfo = 'Nessun frame ricevuto';
  double? _meanLuma;
  Uint8List? _jpeg;
  String _jpegReference = '';
  String _lastExtractMetrics = '—';
  int? _rssBytes;
  int? _previewReadyMs;
  int _previewStartedAtUs = 0;
  int? _lastCallbackAtUs;
  int? _lastProcessingStartUs;
  int? _lastProcessingEndUs;
  final SerialCameraOperations _cameraQueue = SerialCameraOperations();

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _clock.start();
    _stats.reset(0);
    _refresh = Timer.periodic(const Duration(seconds: 1), (_) => _refreshUi());
    if (kIsWeb) return;
    _startCamera();
  }

  void _refreshUi() {
    if (!mounted) return;
    if (!kIsWeb) {
      try {
        _rssBytes = ProcessInfo.currentRss;
      } catch (_) {
        _rssBytes = null;
      }
    }
    setState(() {});
  }

  Future<void> _startCamera() => _enqueueCamera(_startCameraInternal);

  Future<void> _startCameraInternal() async {
    if (_disposed || _running || _controller != null || kIsWeb) return;
    _wantedRunning = true;
    try {
      final permission = await Permission.camera.request();
      if (!permission.isGranted) throw StateError('Permesso fotocamera negato');
      final cameras = await availableCameras();
      if (cameras.isEmpty) throw StateError('Nessuna fotocamera disponibile');
      final camera = cameras.firstWhere(
        (item) => item.lensDirection == CameraLensDirection.back,
        orElse: () => throw StateError('Fotocamera posteriore non disponibile'),
      );
      final controller = CameraController(
        camera,
        _resolution,
        enableAudio: false,
        imageFormatGroup: _format,
      );
      _controller = controller;
      await controller.initialize();
      if (!_wantedRunning || _disposed) {
        await controller.dispose();
        if (identical(_controller, controller)) _controller = null;
        return;
      }
      await controller.startImageStream(_onFrame);
      _running = true;
      _error = null;
      _rebuildRing();
      if (mounted) setState(() {});
    } catch (error) {
      final controller = _controller;
      _controller = null;
      _running = false;
      try {
        await controller?.dispose();
      } catch (_) {}
      _error = error.toString();
      if (mounted) setState(() {});
    }
  }

  Future<void> _stopCamera({bool preserveIntent = false}) =>
      _enqueueCamera(() => _stopCameraInternal(preserveIntent: preserveIntent));

  Future<void> _stopCameraInternal({bool preserveIntent = false}) async {
    if (!preserveIntent) _wantedRunning = false;
    final controller = _controller;
    _controller = null;
    _running = false;
    if (controller != null) {
      try {
        if (controller.value.isStreamingImages) {
          await controller.stopImageStream();
        }
      } catch (_) {}
      try {
        await controller.dispose();
      } catch (_) {}
    }
    if (mounted) setState(() {});
  }

  Future<void> _restartCamera() => _enqueueCamera(() async {
    final resume = _wantedRunning;
    await _stopCameraInternal(preserveIntent: true);
    if (resume && mounted) await _startCameraInternal();
  });

  Future<void> _enqueueCamera(Future<void> Function() operation) {
    return _cameraQueue.run(operation);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.inactive ||
        state == AppLifecycleState.paused ||
        state == AppLifecycleState.detached) {
      final shouldResume = _wantedRunning;
      unawaited(_stopCamera(preserveIntent: shouldResume));
    } else if (state == AppLifecycleState.resumed && _wantedRunning) {
      unawaited(_startCamera());
    }
  }

  void _rebuildRing() {
    if (_mode != SpikeMode.buffer && _mode != SpikeMode.extraction) {
      _ring = null;
      return;
    }
    _ring = FrameRingBuffer(
      durationUs: _bufferDurationMs * 1000,
      maxMemoryBytes: _memoryLimitMiB * 1024 * 1024,
    );
  }

  void _onFrame(CameraImage image) {
    final receivedAt = _clock.elapsedMicroseconds;
    _lastCallbackAtUs = receivedAt;
    _stats.receivedAt(receivedAt);
    _frameInfo =
        '${image.width}×${image.height} · ${image.format.group.name} · '
        '${image.planes.length} piani · '
        '${image.planes.map((p) => '${p.bytesPerRow}/${p.bytesPerPixel ?? 1}').join(', ')} B/riga,pixel · '
        '${image.planes.fold<int>(0, (sum, p) => sum + p.bytes.length)} B';
    if (_busy) {
      _stats.droppedByApplication();
      return;
    }
    _busy = true;
    final workStart = _clock.elapsedMicroseconds;
    _lastProcessingStartUs = workStart;
    try {
      if (_mode == SpikeMode.luminance) {
        _meanLuma = _calculateLuma(image, _roiPercent / 100);
      } else if (_mode == SpikeMode.buffer || _mode == SpikeMode.extraction) {
        final copied = SpikeFrame.copyOf(
          image,
          receivedAt,
          lumaOnly: _mode == SpikeMode.buffer && _lumaOnlyBuffer,
        );
        if (!(_ring?.add(copied) ?? false)) _stats.droppedByApplication();
      }
      _stats.processed(
        Duration(microseconds: _clock.elapsedMicroseconds - workStart),
      );
    } catch (_) {
      _stats.droppedByApplication();
    } finally {
      _lastProcessingEndUs = _clock.elapsedMicroseconds;
      _busy = false;
    }
  }

  bool _lumaOnlyBuffer = false;

  double _calculateLuma(CameraImage image, double fraction) {
    if (image.planes.isEmpty) return 0;
    final plane = image.planes.first;
    final w = image.width;
    final h = image.height;
    final roiW = (w * fraction).round().clamp(1, w);
    final roiH = (h * fraction).round().clamp(1, h);
    final left = (w - roiW) ~/ 2;
    final top = (h - roiH) ~/ 2;
    final pixelStride = plane.bytesPerPixel ?? 1;
    var sum = 0;
    var count = 0;
    for (var y = top; y < top + roiH; y++) {
      for (var x = left; x < left + roiW; x++) {
        final index = y * plane.bytesPerRow + x * pixelStride;
        if (index < plane.bytes.length) {
          sum += plane.bytes[index];
          count++;
        }
      }
    }
    return count == 0 ? 0 : sum / count;
  }

  Future<void> _extract() async {
    if (_extracting || _ring == null) return;
    setState(() => _extracting = true);
    final target = _clock.elapsedMicroseconds - _extractOffsetMs * 1000;
    final selectionWatch = Stopwatch()..start();
    final frame = _ring!.closestTo(target);
    final selectionUs = selectionWatch.elapsedMicroseconds;
    if (frame == null ||
        frame.planes.length < 3 && frame.format != ImageFormatGroup.nv21) {
      setState(() {
        _error = 'Nessun frame completo disponibile (il buffer Y non basta per JPEG).';
        _extracting = false;
      });
      return;
    }
    final copyStart = _clock.elapsedMicroseconds;
    try {
      final controller = _controller!;
      final deviceOrientation = switch (controller.value.deviceOrientation) {
        DeviceOrientation.portraitUp => 0,
        DeviceOrientation.landscapeLeft => 90,
        DeviceOrientation.portraitDown => 180,
        DeviceOrientation.landscapeRight => 270,
      };
      final orientation =
          (controller.description.sensorOrientation - deviceOrientation + 360) %
          360;
      final encoded = await encodeSpikeFrame(
        frame,
        rotationDegrees: orientation,
      );
      final elapsedUs = _clock.elapsedMicroseconds - copyStart;
      final directory = await getTemporaryDirectory();
      final outputDir = Directory(
        '${directory.path}${Platform.pathSeparator}camera_stream_spike',
      );
      await outputDir.create(recursive: true);
      final file = File('${outputDir.path}${Platform.pathSeparator}latest.jpg');
      final writeWatch = Stopwatch()..start();
      await file.writeAsBytes(encoded.bytes, flush: true);
      final writeUs = writeWatch.elapsedMicroseconds;
      _previewStartedAtUs = _clock.elapsedMicroseconds;
      setState(() {
        _jpeg = encoded.bytes;
        _jpegReference =
            'Callback monotono +${frame.timestampUs} µs · offset richiesto $_extractOffsetMs ms · non timestamp sensore';
        _previewReadyMs = null;
        _lastExtractMetrics =
            'Selezione ${selectionUs ~/ 1000} ms · preparazione/copia ${encoded.transferUs} µs · '
            'YUV→RGB ${encoded.conversionUs ~/ 1000} ms · JPEG ${encoded.jpegUs ~/ 1000} ms · '
            'file ${writeUs ~/ 1000} ms · totale ${elapsedUs ~/ 1000} ms · ${encoded.bytes.length} B';
      });
    } catch (error) {
      _error = 'Estrazione: $error';
    } finally {
      if (mounted) setState(() => _extracting = false);
    }
  }

  String _ms(double? us) =>
      us == null ? '—' : '${(us / 1000).toStringAsFixed(2)} ms';
  String _bytes(int? value) => value == null
      ? 'non disponibile'
      : '${(value / 1048576).toStringAsFixed(1)} MiB';

  String _summary() {
    final s = _stats.snapshot(_clock.elapsedMicroseconds);
    return 'Camera stream spike\n'
        'Profilo richiesto: ${_resolution.name}; frame: $_frameInfo\n'
        'Modalità: ${_mode.label}; durata: ${(s.durationUs / 1e6).toStringAsFixed(1)} s\n'
        'FPS ricevuti/elaborati: ${s.receivedFps.toStringAsFixed(1)} / ${s.processedFps.toStringAsFixed(1)}; '
        'frame ${s.receivedFrames}; scarti app ${s.applicationDroppedFrames}\n'
        'Intervalli µs avg/min/max: ${s.meanIntervalUs?.toStringAsFixed(0) ?? "—"} / ${s.minimumIntervalUs ?? "—"} / ${s.maximumIntervalUs ?? "—"}; '
        'P50/P95/P99 ${s.p50IntervalUs?.toStringAsFixed(0) ?? "—"}/${s.p95IntervalUs?.toStringAsFixed(0) ?? "—"}/${s.p99IntervalUs?.toStringAsFixed(0) ?? "—"}\n'
        'RSS: ${_bytes(_rssBytes)}; buffer ${_ring?.length ?? 0} frame, ${_bytes(_ring?.memoryBytes)}';
  }

  @override
  Widget build(BuildContext context) {
    if (kIsWeb) {
      return const Scaffold(
        body: Center(
          child: Text(
            'Lo spike camera richiede Android/iOS; questa schermata resta compilabile sul Web.',
          ),
        ),
      );
    }
    final stats = _stats.snapshot(_clock.elapsedMicroseconds);
    return Scaffold(
      appBar: AppBar(title: const Text('Camera stream spike')),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(12),
          children: [
            AspectRatio(
              aspectRatio: 16 / 9,
              child: _controller?.value.isInitialized == true
                  ? ClipRRect(
                      borderRadius: BorderRadius.circular(8),
                      child: CameraPreview(_controller!),
                    )
                  : const ColoredBox(
                      color: Colors.black12,
                      child: Center(child: Text('Fotocamera non avviata')),
                    ),
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 4,
              children: [
                DropdownButton<ResolutionPreset>(
                  value: _resolution,
                  items: const [
                    DropdownMenuItem(
                      value: ResolutionPreset.low,
                      child: Text('640×480 · low'),
                    ),
                    DropdownMenuItem(
                      value: ResolutionPreset.high,
                      child: Text('1280×720 · high'),
                    ),
                    DropdownMenuItem(
                      value: ResolutionPreset.veryHigh,
                      child: Text('1920×1080 · veryHigh'),
                    ),
                  ],
                  onChanged: (value) async {
                    if (value != null) {
                      _resolution = value;
                      await _restartCamera();
                    }
                  },
                ),
                DropdownButton<ImageFormatGroup>(
                  value: _format,
                  items: const [
                    DropdownMenuItem(
                      value: ImageFormatGroup.yuv420,
                      child: Text('YUV420'),
                    ),
                    DropdownMenuItem(
                      value: ImageFormatGroup.nv21,
                      child: Text('NV21'),
                    ),
                  ],
                  onChanged: (value) async {
                    if (value != null) {
                      _format = value;
                      await _restartCamera();
                    }
                  },
                ),
                DropdownButton<SpikeMode>(
                  value: _mode,
                  items: SpikeMode.values
                      .map(
                        (m) => DropdownMenuItem(value: m, child: Text(m.label)),
                      )
                      .toList(),
                  onChanged: (value) {
                    if (value != null) {
                      setState(() {
                        _mode = value;
                        _rebuildRing();
                      });
                    }
                  },
                ),
              ],
            ),
            if (_mode == SpikeMode.luminance)
              Row(
                children: [
                  const Text('ROI centrale'),
                  Expanded(
                    child: Slider(
                      value: _roiPercent,
                      min: 10,
                      max: 100,
                      divisions: 9,
                      label: '${_roiPercent.round()}%',
                      onChanged: (v) => setState(() => _roiPercent = v),
                    ),
                  ),
                  Text('${_roiPercent.round()}%'),
                ],
              ),
            if (_mode == SpikeMode.buffer || _mode == SpikeMode.extraction)
              Wrap(
                spacing: 8,
                children: [
                  DropdownButton<int>(
                    value: _bufferDurationMs,
                    items: const [500, 1000, 2000]
                        .map(
                          (v) => DropdownMenuItem(
                            value: v,
                            child: Text('Buffer ${v}ms'),
                          ),
                        )
                        .toList(),
                    onChanged: (v) => setState(() {
                      _bufferDurationMs = v!;
                      _rebuildRing();
                    }),
                  ),
                  DropdownButton<int>(
                    value: _memoryLimitMiB,
                    items: const [16, 32, 64, 96, 128]
                        .map(
                          (v) =>
                              DropdownMenuItem(value: v, child: Text('$v MiB')),
                        )
                        .toList(),
                    onChanged: (v) => setState(() {
                      _memoryLimitMiB = v!;
                      _rebuildRing();
                    }),
                  ),
                  if (_mode == SpikeMode.buffer)
                    FilterChip(
                      label: const Text('Solo Y'),
                      selected: _lumaOnlyBuffer,
                      onSelected: (v) => setState(() {
                        _lumaOnlyBuffer = v;
                        _rebuildRing();
                      }),
                    ),
                  if (_mode == SpikeMode.extraction)
                    DropdownButton<int>(
                      value: _extractOffsetMs,
                      items: const [0, 250, 500]
                          .map(
                            (v) => DropdownMenuItem(
                              value: v,
                              child: Text('−${v}ms'),
                            ),
                          )
                          .toList(),
                      onChanged: (v) => setState(() => _extractOffsetMs = v!),
                    ),
                ],
              ),
            Wrap(
              spacing: 8,
              children: [
                FilledButton(
                  onPressed: _running ? null : _startCamera,
                  child: const Text('Avvia'),
                ),
                OutlinedButton(
                  onPressed: _running ? _stopCamera : null,
                  child: const Text('Arresta'),
                ),
                OutlinedButton(
                  onPressed: () {
                    setState(() {
                      _stats.reset(_clock.elapsedMicroseconds);
                      _ring?.clear();
                    });
                  },
                  child: const Text('Azzera statistiche'),
                ),
                if (_mode == SpikeMode.extraction)
                  FilledButton(
                    onPressed: _extracting ? null : _extract,
                    child: Text(
                      _extracting ? 'Estrazione…' : 'Estrai fotogramma',
                    ),
                  ),
              ],
            ),
            if (_error != null)
              Text(
                _error!,
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(12),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      'Diagnostica · ${stats.durationUs ~/ 1000000}s',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                    Text(
                      'Ricevuti ${stats.receivedFps.toStringAsFixed(1)} FPS · elaborati ${stats.processedFps.toStringAsFixed(1)} FPS · frame ${stats.receivedFrames} · scarti app ${stats.applicationDroppedFrames}',
                    ),
                    Text(
                      'Intervallo µs avg/min/max: ${stats.meanIntervalUs?.toStringAsFixed(0) ?? "—"}/${stats.minimumIntervalUs ?? "—"}/${stats.maximumIntervalUs ?? "—"} · P50/P95/P99 ${stats.p50IntervalUs?.toStringAsFixed(0) ?? "—"}/${stats.p95IntervalUs?.toStringAsFixed(0) ?? "—"}/${stats.p99IntervalUs?.toStringAsFixed(0) ?? "—"}',
                    ),
                    Text(
                      'Elaborazione avg/max: ${_ms(stats.meanProcessingUs)}/${_ms(stats.maximumProcessingUs?.toDouble())} · perdite sorgente: non misurabili (plugin senza timestamp/ID frame)',
                    ),
                    Text(_frameInfo),
                    Text(
                      'Clock monotono µs · callback ${_lastCallbackAtUs ?? "—"} · inizio elaborazione ${_lastProcessingStartUs ?? "—"} · fine ${_lastProcessingEndUs ?? "—"} · timestamp sensore: non esposto dal plugin',
                    ),
                    if (_meanLuma != null)
                      Text(
                        'Luminanza media ROI: ${_meanLuma!.toStringAsFixed(1)}',
                      ),
                    Text(
                      'Buffer: ${_ring?.length ?? 0} frame · ${_bytes(_ring?.memoryBytes)} · copertura ${_ring == null ? 0 : _ring!.coveredDurationUs ~/ 1000} ms · sostituiti ${_ring?.replacedFrames ?? 0} · memoria processo ${_bytes(_rssBytes)}',
                    ),
                    if (_mode == SpikeMode.extraction)
                      Text('Estrazione: $_lastExtractMetrics'),
                    if (_previewReadyMs != null)
                      Text('Preview disponibile dopo $_previewReadyMs ms'),
                  ],
                ),
              ),
            ),
            if (_jpeg != null)
              Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(_jpegReference),
                  Image.memory(
                    _jpeg!,
                    fit: BoxFit.contain,
                    frameBuilder: (context, child, frame, sync) {
                      if (frame != null && _previewReadyMs == null) {
                        WidgetsBinding.instance.addPostFrameCallback((_) {
                          if (mounted && _previewReadyMs == null) {
                            setState(
                              () => _previewReadyMs =
                                  (_clock.elapsedMicroseconds -
                                      _previewStartedAtUs) ~/
                                  1000,
                            );
                          }
                        });
                      }
                      return child;
                    },
                  ),
                ],
              ),
            const SizedBox(height: 8),
            OutlinedButton.icon(
              onPressed: () =>
                  Clipboard.setData(ClipboardData(text: _summary())),
              icon: const Icon(Icons.copy),
              label: const Text('Copia riepilogo prova'),
            ),
          ],
        ),
      ),
    );
  }

  @override
  void dispose() {
    _disposed = true;
    WidgetsBinding.instance.removeObserver(this);
    _refresh?.cancel();
    _wantedRunning = false;
    final controller = _controller;
    _controller = null;
    if (controller != null) {
      unawaited(() async {
        try {
          if (controller.value.isStreamingImages) {
            await controller.stopImageStream();
          }
        } catch (_) {}
        try {
          await controller.dispose();
        } catch (_) {}
      }());
    }
    super.dispose();
  }
}
