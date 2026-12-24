import 'dart:async';
import 'dart:io';

import 'package:camera/camera.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';

import '../application/capture_performance_diagnostics.dart';
import '../domain/capture_contracts.dart';
import 'capture_photo_file_probe.dart';

typedef CaptureMetadataFactory = Future<CaptureMetadata> Function({
  required File file,
  required DateTime capturedAt,
  required String mimeType,
});

typedef CameraBackendFactory = CameraBackend Function();

ResolutionPreset resolutionPresetForPhotoProfile(CapturePhotoProfile profile) =>
    switch (profile) {
      CapturePhotoProfile.economy => ResolutionPreset.high,
      CapturePhotoProfile.standard => ResolutionPreset.veryHigh,
      CapturePhotoProfile.highQuality => ResolutionPreset.max,
    };

abstract interface class CameraBackend {
  Stream<CaptureFrame> get analysisFrames;

  Future<void> start();

  Widget buildPreview();

  Future<File> takePicture();

  Future<void> stop();
}

abstract interface class PreviewableCaptureSource implements CaptureSource {
  Widget buildPreview();
}

class FileCapturePayload implements CapturePayload {
  const FileCapturePayload({required this.file, required this.byteLength});

  final File file;

  @override
  final int byteLength;

  @override
  Stream<List<int>> openRead() => file.openRead();
}

class LocalCameraCaptureSource implements PreviewableCaptureSource {
  LocalCameraCaptureSource({
    required this.deviceId,
    required this.metadataFactory,
    this.photoProfile = CapturePhotoProfile.standard,
    this.cameraBackendFactory,
    DateTime Function()? clock,
    CapturePerformanceDiagnostics? diagnostics,
  }) : _clock = clock ?? DateTime.now,
       _diagnostics = diagnostics ?? CapturePerformanceDiagnostics.instance;

  @override
  final CaptureDeviceId deviceId;

  final CaptureMetadataFactory metadataFactory;
  final CapturePhotoProfile photoProfile;
  final CameraBackendFactory? cameraBackendFactory;
  final DateTime Function() _clock;
  final CapturePerformanceDiagnostics _diagnostics;
  CameraBackend? _backend;
  Future<void> _operationTail = Future<void>.value();
  bool _captureQueued = false;

  bool get isStarted => _backend != null;

  @override
  Widget buildPreview() => _backend?.buildPreview() ?? const SizedBox.shrink();

  @override
  Stream<CaptureFrame> get analysisFrames =>
      _backend?.analysisFrames ?? const Stream<CaptureFrame>.empty();

  @override
  Future<void> start() => _serialize(() async {
    if (_backend != null) return;
    if (kIsWeb) {
      throw UnsupportedError('La fotocamera nativa non è disponibile sul Web.');
    }

    final backend =
        cameraBackendFactory?.call() ?? _PluginCameraBackend(photoProfile);
    try {
      await backend.start();
      _backend = backend;
    } catch (error, stackTrace) {
      try {
        await backend.stop();
      } on Object {
        // Keep the initialization failure as the useful error for the caller.
      }
      Error.throwWithStackTrace(error, stackTrace);
    }
  });

  @override
  Stream<CapturedPhoto> capture(CaptureRequest request) async* {
    if (_captureQueued) {
      throw StateError('A camera capture is already in progress.');
    }
    _captureQueued = true;
    final previous = _operationTail;
    final release = Completer<void>();
    _operationTail = release.future;
    try {
      await previous;
      final backend = _backend;
      if (backend == null) {
        throw StateError('The local camera source has not been started.');
      }
      var emitted = false;
      for (var index = 0; index < request.frameCount; index++) {
        if (index > 0 && request.frameInterval > Duration.zero) {
          await Future<void>.delayed(request.frameInterval);
        }
        final cameraWatch = Stopwatch()..start();
        final file = await backend.takePicture();
        _diagnostics.record('camera_take_picture_ms', cameraWatch.elapsed);
        _diagnostics.recordSinceCapture('press_to_camera_complete_ms');

        if (_diagnostics.enabled) {
          final probeWatch = Stopwatch()..start();
          final byteLength = await file.length();
          final dimensions = await readJpegDimensions(file);
          _diagnostics.record('photo_probe_ms', probeWatch.elapsed);
          _diagnostics.recordPhoto(
            bytes: byteLength,
            width: dimensions?.$1,
            height: dimensions?.$2,
          );
        }

        final metadataWatch = Stopwatch()..start();
        final metadata = await metadataFactory(
          file: file,
          capturedAt: _clock().toUtc(),
          mimeType: 'image/jpeg',
        );
        _diagnostics.record('metadata_factory_ms', metadataWatch.elapsed);
        final photo = CapturedPhoto(
          metadata: metadata,
          payload: FileCapturePayload(
            file: file,
            byteLength: metadata.byteLength,
          ),
        );
        yield photo;
        emitted = true;
      }
      if (!emitted) {
        throw StateError('The camera did not produce a photograph.');
      }
    } finally {
      release.complete();
      _captureQueued = false;
    }
  }

  @override
  Future<void> stop() => _serialize(() async {
    final backend = _backend;
    _backend = null;
    if (backend != null) await backend.stop();
  });

  Future<T> _serialize<T>(Future<T> Function() action) {
    final previous = _operationTail;
    final release = Completer<void>();
    _operationTail = release.future;
    return () async {
      await previous;
      try {
        return await action();
      } finally {
        release.complete();
      }
    }();
  }
}

class _PluginCameraBackend implements CameraBackend {
  _PluginCameraBackend(this.photoProfile);

  final CapturePhotoProfile photoProfile;
  CameraController? _controller;

  @override
  Stream<CaptureFrame> get analysisFrames => const Stream<CaptureFrame>.empty();

  @override
  Future<void> start() async {
    final cameras = await availableCameras();
    if (cameras.isEmpty) {
      throw StateError('Nessuna fotocamera disponibile sul dispositivo.');
    }
    final camera = cameras.firstWhere(
      (candidate) => candidate.lensDirection == CameraLensDirection.back,
      orElse: () => cameras.first,
    );
    final requested = resolutionPresetForPhotoProfile(photoProfile);
    final candidates = switch (requested) {
      ResolutionPreset.max => [
        ResolutionPreset.max,
        ResolutionPreset.ultraHigh,
        ResolutionPreset.veryHigh,
        ResolutionPreset.high,
      ],
      ResolutionPreset.veryHigh => [
        ResolutionPreset.veryHigh,
        ResolutionPreset.high,
        ResolutionPreset.medium,
      ],
      _ => [
        ResolutionPreset.high,
        ResolutionPreset.medium,
        ResolutionPreset.low,
      ],
    };
    Object? lastError;
    StackTrace? lastStackTrace;
    for (final preset in candidates) {
      final controller = CameraController(camera, preset, enableAudio: false);
      try {
        await controller.initialize();
        _controller = controller;
        return;
      } on Object catch (error, stackTrace) {
        lastError = error;
        lastStackTrace = stackTrace;
        try {
          await controller.dispose();
        } on Object {
          // Keep trying lower presets; the final initialization error is useful.
        }
      }
    }
    Error.throwWithStackTrace(lastError!, lastStackTrace!);
  }

  @override
  Widget buildPreview() {
    final controller = _controller;
    if (controller == null || !controller.value.isInitialized) {
      return const SizedBox.shrink();
    }
    return CameraPreview(controller);
  }

  @override
  Future<File> takePicture() async {
    final controller = _controller;
    if (controller == null || !controller.value.isInitialized) {
      throw StateError('La fotocamera non è inizializzata.');
    }
    final image = await controller.takePicture();
    return File(image.path);
  }

  @override
  Future<void> stop() async {
    final controller = _controller;
    _controller = null;
    if (controller != null) await controller.dispose();
  }
}
