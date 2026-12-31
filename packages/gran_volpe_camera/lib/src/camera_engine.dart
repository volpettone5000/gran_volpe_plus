import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'camera_models.dart';

/// A low-rate, platform-neutral source of camera crossing candidates.
/// It never exposes frame buffers, tensors, athlete identities or race passages.
abstract interface class CameraEngine {
  Stream<CameraEvent> get events;
  Future<bool> isSupported();
  Future<CameraCapabilities?> getCapabilities();
  Future<CameraEngineInfo?> getEngineInfo();
  Future<CameraOperationResult> initialize();
  Future<CameraOperationResult> configure(CameraConfiguration configuration);
  Future<CameraOperationResult> start();
  Future<CameraOperationResult> stop();
  Future<CameraEngineStatus?> getStatus();
  Future<List<CameraPhotoReference>> getPhotoReferences(String eventId);
  Future<CameraOperationResult> dispose();
}

/// A future device-local implementation can use this seam without affecting race code.
abstract interface class NativeCameraSource implements CameraEngine {}

/// Reserved seam for a later authenticated LAN adapter. No network is implemented here.
abstract interface class RemoteCameraSource implements CameraEngine {}

class MethodChannelCameraEngine implements NativeCameraSource {
  MethodChannelCameraEngine({
    MethodChannel? methodChannel,
    EventChannel? eventChannel,
  }) : _methods = methodChannel ?? const MethodChannel(_methodsName),
       _eventChannel = eventChannel ?? const EventChannel(_eventsName);

  static const _methodsName = 'com.granvolpe.camera/methods';
  static const _eventsName = 'com.granvolpe.camera/events';
  final MethodChannel _methods;
  final EventChannel _eventChannel;

  @override
  Stream<CameraEvent> get events =>
      _eventChannel.receiveBroadcastStream().map(CameraEvent.fromWire);

  @override
  Future<bool> isSupported() async {
    try {
      return await _methods.invokeMethod<bool>('isSupported') ?? false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }

  @override
  Future<CameraCapabilities?> getCapabilities() =>
      _callModel('getCapabilities', CameraCapabilities.fromWire);

  @override
  Future<CameraEngineInfo?> getEngineInfo() =>
      _callModel('getEngineInfo', CameraEngineInfo.fromWire);

  @override
  Future<CameraOperationResult> initialize() => _operation('initialize');

  @override
  Future<CameraOperationResult> configure(CameraConfiguration configuration) =>
      _operation('configure', configuration.toWireMap());

  @override
  Future<CameraOperationResult> start() => _operation('start');

  @override
  Future<CameraOperationResult> stop() => _operation('stop');

  @override
  Future<CameraEngineStatus?> getStatus() =>
      _callModel('getStatus', CameraEngineStatus.fromWire);

  @override
  Future<List<CameraPhotoReference>> getPhotoReferences(String eventId) async {
    final result = await _operation('getPhotoReferences', {'eventId': eventId});
    if (result.status == CameraOperationStatus.notImplemented ||
        result.status == CameraOperationStatus.unavailable) {
      return const [];
    }
    return const [];
  }

  @override
  Future<CameraOperationResult> dispose() => _operation('dispose');

  /// Explicit debug-only handshake. It does not open CameraX or timestamp a race.
  Future<CameraOperationResult> emitSimulatedDiagnosticEvent() async {
    if (!kDebugMode) {
      return const CameraOperationResult(
        CameraOperationStatus.unavailable,
        message: 'Diagnostic simulation is only available in debug builds.',
      );
    }
    return _operation('simulateDiagnosticEvent');
  }

  /// Appends a SIMULATED URI to a prior simulated event; it does not point to a JPEG.
  Future<CameraOperationResult> emitSimulatedPhotoAvailable(
    String eventId,
  ) async {
    if (!kDebugMode) {
      return const CameraOperationResult(CameraOperationStatus.unavailable);
    }
    return _operation('simulatePhotoAvailable', {'eventId': eventId});
  }

  Future<T?> _callModel<T>(String method, T Function(Object?) parse) async {
    try {
      final value = await _methods.invokeMethod<Object?>(method);
      return parse(value);
    } on MissingPluginException {
      return null;
    } on PlatformException {
      return null;
    }
  }

  Future<CameraOperationResult> _operation(
    String method, [
    Map<String, Object?>? arguments,
  ]) async {
    try {
      return CameraOperationResult.fromWire(
        await _methods.invokeMethod<Object?>(method, arguments),
      );
    } on MissingPluginException {
      return CameraOperationResult(
        CameraOperationStatus.unavailable,
        message: 'Native camera plugin is unavailable on this platform.',
        operation: method,
      );
    } on PlatformException catch (error) {
      return CameraOperationResult(
        CameraOperationStatus.error,
        message: error.message ?? error.code,
        operation: method,
      );
    }
  }
}
