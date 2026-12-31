import 'dart:async';

import 'package:flutter/foundation.dart';

import 'camera_engine.dart';
import 'camera_models.dart';

/// Explicit test/development source. It is never selected by the native factory.
@visibleForTesting
class SimulatedCameraEngine implements CameraEngine {
  SimulatedCameraEngine({this.enabled = false});

  final bool enabled;
  final _controller = StreamController<CameraEvent>.broadcast();
  static final Stopwatch _clock = Stopwatch()..start();
  int _sequence = 0;
  String? _sessionId;

  @override
  Stream<CameraEvent> get events => _controller.stream;
  @override
  Future<bool> isSupported() async => enabled;
  @override
  Future<CameraCapabilities?> getCapabilities() async => null;
  @override
  Future<CameraEngineInfo?> getEngineInfo() async => null;
  @override
  Future<CameraEngineStatus?> getStatus() async => CameraEngineStatus(
    status: enabled
        ? CameraOperationStatus.ok
        : CameraOperationStatus.unavailable,
    state: enabled ? 'SIMULATED' : 'DISABLED',
    detail: 'No camera hardware is used by this source.',
  );
  @override
  Future<CameraOperationResult> initialize() async =>
      _notImplemented('initialize');
  @override
  Future<CameraOperationResult> configure(
    CameraConfiguration configuration,
  ) async => _notImplemented('configure');
  @override
  Future<CameraOperationResult> start() async => _notImplemented('start');
  @override
  Future<CameraOperationResult> stop() async => _notImplemented('stop');
  @override
  Future<List<CameraPhotoReference>> getPhotoReferences(String eventId) async =>
      const [];
  @override
  Future<CameraOperationResult> dispose() async {
    await _controller.close();
    return const CameraOperationResult(CameraOperationStatus.ok);
  }

  Future<void> emitCrossing() async {
    if (!enabled || _controller.isClosed) return;
    _sessionId ??= 'sim-session-${DateTime.now().microsecondsSinceEpoch}';
    _sequence++;
    final eventId = '$_sessionId:$_sequence';
    _controller.add(
      CameraCrossingEvent(
        schemaVersion: 2,
        origin: CameraEventOrigin.simulated,
        eventId: eventId,
        sessionId: _sessionId!,
        deviceId: 'simulated-device',
        sequenceNumber: BigInt.from(_sequence),
        sourceTimestampNs: BigInt.from(_clock.elapsedMicroseconds * 1000),
        clockDomain: 'SIMULATED_MONOTONIC',
        confirmationElapsedRealtimeNs: null,
        estimatedUtcEpochMs: null,
        timestampUncertaintyNs: null,
        detector: 'SIMULATED',
        tracking: 'SIMULATED',
        trackIdTemporary: BigInt.from(_sequence),
        confidence: null,
        crossingPoint: const CameraPoint(.5, .7),
        positionAlongSegment: .5,
        geometricDirection: 'TOP_TO_BOTTOM',
        predominantImageDirection: 'TOP_TO_BOTTOM',
        classification: 'UNCERTAIN',
        uncertaintyReason: 'SIMULATED_TEST_EVENT',
        photoAvailability: 'NOT_IMPLEMENTED',
        photoReferences: const [],
        engineVersion: 'simulated-test',
      ),
    );
  }

  CameraOperationResult _notImplemented(String operation) =>
      CameraOperationResult(
        CameraOperationStatus.notImplemented,
        operation: operation,
        message: 'Simulated source does not acquire camera frames.',
      );
}
