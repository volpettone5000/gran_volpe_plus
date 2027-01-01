enum CameraOperationStatus {
  ok,
  unavailable,
  notImplemented,
  invalidConfiguration,
  error,
}

class CameraOperationResult {
  const CameraOperationResult(this.status, {this.message, this.operation});

  final CameraOperationStatus status;
  final String? message;
  final String? operation;

  bool get succeeded => status == CameraOperationStatus.ok;

  factory CameraOperationResult.fromWire(Object? value) {
    final map = _map(value);
    return CameraOperationResult(
      _operationStatus(map['status']),
      message: map['message'] as String?,
      operation: map['operation'] as String?,
    );
  }
}

class CameraCapabilities {
  const CameraCapabilities({
    required this.apiLevel,
    required this.minimumCameraApi,
    required this.cameraFeaturePresent,
    required this.platformSupported,
    required this.engineImplementation,
    required this.preview,
    required this.liveDetection,
    required this.photoCapture,
  });

  final int apiLevel;
  final int minimumCameraApi;
  final bool cameraFeaturePresent;
  final bool platformSupported;
  final String engineImplementation;
  final String preview;
  final String liveDetection;
  final String photoCapture;

  factory CameraCapabilities.fromWire(Object? value) {
    final map = _map(value);
    return CameraCapabilities(
      apiLevel: _int(map['apiLevel']),
      minimumCameraApi: _int(map['minimumCameraApi']),
      cameraFeaturePresent: map['cameraFeaturePresent'] == true,
      platformSupported: map['platformSupported'] == true,
      engineImplementation: _string(map['engineImplementation']),
      preview: _string(map['preview']),
      liveDetection: _string(map['liveDetection']),
      photoCapture: _string(map['photoCapture']),
    );
  }
}

class CameraEngineInfo {
  const CameraEngineInfo({
    required this.name,
    required this.referenceEngineVersion,
    required this.implementationStatus,
    required this.detectorsDeclared,
    required this.trackersDeclared,
    required this.timestampDomain,
  });

  final String name;
  final String referenceEngineVersion;
  final String implementationStatus;
  final List<String> detectorsDeclared;
  final List<String> trackersDeclared;
  final String timestampDomain;

  factory CameraEngineInfo.fromWire(Object? value) {
    final map = _map(value);
    return CameraEngineInfo(
      name: _string(map['name']),
      referenceEngineVersion: _string(map['referenceEngineVersion']),
      implementationStatus: _string(map['implementationStatus']),
      detectorsDeclared: _stringList(map['detectorsDeclared']),
      trackersDeclared: _stringList(map['trackersDeclared']),
      timestampDomain: _string(map['timestampDomain']),
    );
  }
}

class CameraEngineStatus {
  const CameraEngineStatus({
    required this.status,
    required this.state,
    this.detail,
    this.telemetry = const {},
  });

  final CameraOperationStatus status;
  final String state;
  final String? detail;
  final Map<String, Object?> telemetry;

  factory CameraEngineStatus.fromWire(Object? value) {
    final map = _map(value);
    return CameraEngineStatus(
      status: _operationStatus(map['status']),
      state: _string(map['state']),
      detail: map['detail'] as String?,
      telemetry: map.map((key, value) => MapEntry(key, value)),
    );
  }
}

class CameraConfiguration {
  const CameraConfiguration({
    this.requestedWidth = 1280,
    this.requestedHeight = 720,
    this.requestedFps = 30,
    this.lockAeTargetFps = false,
    this.geometryEveryFrame = true,
    this.usePerformancePreview = false,
    this.detector = 'EfficientDet-Lite0 INT8',
    this.tracking = 'H',
    this.aiEnabled = true,
    this.inferenceFps = 15,
    this.lineA = const CameraPoint(.15, .78),
    this.lineB = const CameraPoint(.85, .78),
    this.validSide = 1,
  });

  final int requestedWidth;
  final int requestedHeight;
  final int requestedFps;
  final bool lockAeTargetFps;
  final bool geometryEveryFrame;
  final bool usePerformancePreview;
  final String detector;
  final String tracking;
  final bool aiEnabled;
  final int inferenceFps;
  final CameraPoint lineA;
  final CameraPoint lineB;
  final int validSide;

  Map<String, Object> toWireMap() => {
    'requestedWidth': requestedWidth,
    'requestedHeight': requestedHeight,
    'requestedFps': requestedFps,
    'lockAeTargetFps': lockAeTargetFps,
    'geometryEveryFrame': geometryEveryFrame,
    'usePerformancePreview': usePerformancePreview,
    'detector': detector,
    'tracking': tracking,
    'aiEnabled': aiEnabled,
    'inferenceFps': inferenceFps,
    'lineA': lineA.toWireMap(),
    'lineB': lineB.toWireMap(),
    'validSide': validSide,
  };
}

class CameraPoint {
  const CameraPoint(this.x, this.y);
  final double x;
  final double y;
  Map<String, double> toWireMap() => {'x': x, 'y': y};
}

sealed class CameraEvent {
  const CameraEvent({required this.schemaVersion, required this.origin});
  final int schemaVersion;
  final CameraEventOrigin origin;

  factory CameraEvent.fromWire(Object? value) {
    final map = _map(value);
    final type = _string(map['type']);
    final origin = _string(map['origin']) == 'SIMULATED'
        ? CameraEventOrigin.simulated
        : CameraEventOrigin.live;
    switch (type) {
      case 'crossingDetected':
        return CameraCrossingEvent.fromWire(map, origin);
      case 'photoAvailable':
        return CameraPhotoAvailable.fromWire(map, origin);
      case 'stateChanged':
        return CameraStateChanged.fromWire(map, origin);
      case 'failure':
        return CameraEngineFailure.fromWire(map, origin);
      case 'sessionEnded':
        return CameraSessionEnded.fromWire(map, origin);
      default:
        throw FormatException('Unknown camera event type: $type');
    }
  }
}

enum CameraEventOrigin { live, simulated }

class CameraCrossingEvent extends CameraEvent {
  const CameraCrossingEvent({
    required super.schemaVersion,
    required super.origin,
    required this.eventId,
    required this.sessionId,
    required this.deviceId,
    required this.sequenceNumber,
    required this.sourceTimestampNs,
    this.crossingTimestampNs,
    this.confirmationSensorTimestampNs,
    required this.clockDomain,
    required this.confirmationElapsedRealtimeNs,
    required this.estimatedUtcEpochMs,
    required this.timestampUncertaintyNs,
    required this.detector,
    required this.tracking,
    required this.trackIdTemporary,
    required this.confidence,
    required this.crossingPoint,
    required this.positionAlongSegment,
    required this.geometricDirection,
    required this.predominantImageDirection,
    required this.classification,
    required this.uncertaintyReason,
    required this.photoAvailability,
    required this.photoReferences,
    required this.engineVersion,
  });

  final String eventId;
  final String sessionId;
  final String deviceId;
  final BigInt sequenceNumber;
  final BigInt sourceTimestampNs;
  final BigInt? crossingTimestampNs;
  final BigInt? confirmationSensorTimestampNs;
  final String clockDomain;
  final BigInt? confirmationElapsedRealtimeNs;
  final BigInt? estimatedUtcEpochMs;
  final BigInt? timestampUncertaintyNs;
  final String detector;
  final String tracking;
  final BigInt? trackIdTemporary;
  final double? confidence;
  final CameraPoint crossingPoint;
  final double? positionAlongSegment;
  final String geometricDirection;
  final String predominantImageDirection;
  final String classification;
  final String? uncertaintyReason;
  final String photoAvailability;
  final List<CameraPhotoReference> photoReferences;
  final String engineVersion;

  CameraCrossingEvent copyWithPhotos(List<CameraPhotoReference> photos) =>
      CameraCrossingEvent(
        schemaVersion: schemaVersion,
        origin: origin,
        eventId: eventId,
        sessionId: sessionId,
        deviceId: deviceId,
        sequenceNumber: sequenceNumber,
        sourceTimestampNs: sourceTimestampNs,
        crossingTimestampNs: crossingTimestampNs,
        confirmationSensorTimestampNs: confirmationSensorTimestampNs,
        clockDomain: clockDomain,
        confirmationElapsedRealtimeNs: confirmationElapsedRealtimeNs,
        estimatedUtcEpochMs: estimatedUtcEpochMs,
        timestampUncertaintyNs: timestampUncertaintyNs,
        detector: detector,
        tracking: tracking,
        trackIdTemporary: trackIdTemporary,
        confidence: confidence,
        crossingPoint: crossingPoint,
        positionAlongSegment: positionAlongSegment,
        geometricDirection: geometricDirection,
        predominantImageDirection: predominantImageDirection,
        classification: classification,
        uncertaintyReason: uncertaintyReason,
        photoAvailability: photos.isEmpty ? photoAvailability : 'READY',
        photoReferences: List.unmodifiable(photos),
        engineVersion: engineVersion,
      );

  factory CameraCrossingEvent.fromWire(
    Map<String, Object?> map,
    CameraEventOrigin origin,
  ) {
    final point = _map(map['crossingPoint']);
    return CameraCrossingEvent(
      schemaVersion: _int(map['schemaVersion']),
      origin: origin,
      eventId: _string(map['eventId']),
      sessionId: _string(map['sessionId']),
      deviceId: _string(map['deviceId']),
      sequenceNumber: _bigInt(map['sequenceNumber'])!,
      sourceTimestampNs: _bigInt(map['sourceTimestampNs'])!,
      crossingTimestampNs: _bigInt(map['crossingTimestampNs']),
      confirmationSensorTimestampNs: _bigInt(
        map['confirmationSensorTimestampNs'],
      ),
      clockDomain: _string(map['clockDomain']),
      confirmationElapsedRealtimeNs: _bigInt(
        map['confirmationElapsedRealtimeNs'],
      ),
      estimatedUtcEpochMs: _bigInt(map['estimatedUtcEpochMs']),
      timestampUncertaintyNs: _bigInt(map['timestampUncertaintyNs']),
      detector: _string(map['detector']),
      tracking: _string(map['tracking']),
      trackIdTemporary: _bigInt(map['trackIdTemporary']),
      confidence: _doubleOrNull(map['confidence']),
      crossingPoint: CameraPoint(_double(point['x']), _double(point['y'])),
      positionAlongSegment: _doubleOrNull(map['positionAlongSegment']),
      geometricDirection: _string(map['geometricDirection']),
      predominantImageDirection: _string(map['predominantImageDirection']),
      classification: _string(map['classification']),
      uncertaintyReason: map['uncertaintyReason'] as String?,
      photoAvailability: _string(map['photoAvailability']),
      photoReferences: _list(map['photoReferences'])
          .map((item) => CameraPhotoReference.fromWire(item, origin))
          .toList(growable: false),
      engineVersion: _string(map['engineVersion']),
    );
  }
}

class CameraPhotoReference {
  const CameraPhotoReference({
    required this.photoId,
    required this.eventId,
    required this.frameId,
    required this.sensorTimestampNs,
    required this.requestedOffsetMs,
    required this.localReference,
    required this.mimeType,
    required this.simulated,
  });

  final String photoId;
  final String eventId;
  final BigInt frameId;
  final BigInt sensorTimestampNs;
  final int requestedOffsetMs;
  final String localReference;
  final String mimeType;
  final bool simulated;

  factory CameraPhotoReference.fromWire(
    Object? value,
    CameraEventOrigin origin,
  ) {
    final map = _map(value);
    return CameraPhotoReference(
      photoId: _string(map['photoId']),
      eventId: _string(map['eventId']),
      frameId: _bigInt(map['frameId'])!,
      sensorTimestampNs: _bigInt(map['sensorTimestampNs'])!,
      requestedOffsetMs: _int(map['requestedOffsetMs']),
      localReference: _string(map['localReference']),
      mimeType: _string(map['mimeType']),
      simulated:
          map['simulated'] == true || origin == CameraEventOrigin.simulated,
    );
  }
}

class CameraPhotoAvailable extends CameraEvent {
  const CameraPhotoAvailable({
    required super.schemaVersion,
    required super.origin,
    required this.eventId,
    required this.photo,
  });
  final String eventId;
  final CameraPhotoReference photo;

  factory CameraPhotoAvailable.fromWire(
    Map<String, Object?> map,
    CameraEventOrigin origin,
  ) => CameraPhotoAvailable(
    schemaVersion: _int(map['schemaVersion']),
    origin: origin,
    eventId: _string(map['eventId']),
    photo: CameraPhotoReference.fromWire(map['photo'], origin),
  );
}

class CameraStateChanged extends CameraEvent {
  const CameraStateChanged({
    required super.schemaVersion,
    required super.origin,
    required this.state,
    this.detail,
  });
  final String state;
  final String? detail;
  factory CameraStateChanged.fromWire(
    Map<String, Object?> map,
    CameraEventOrigin origin,
  ) => CameraStateChanged(
    schemaVersion: _int(map['schemaVersion']),
    origin: origin,
    state: _string(map['state']),
    detail: map['detail'] as String?,
  );
}

class CameraEngineFailure extends CameraEvent {
  const CameraEngineFailure({
    required super.schemaVersion,
    required super.origin,
    required this.code,
    required this.message,
    required this.recoverable,
  });
  final String code;
  final String message;
  final bool recoverable;
  factory CameraEngineFailure.fromWire(
    Map<String, Object?> map,
    CameraEventOrigin origin,
  ) => CameraEngineFailure(
    schemaVersion: _int(map['schemaVersion']),
    origin: origin,
    code: _string(map['code']),
    message: _string(map['message']),
    recoverable: map['recoverable'] == true,
  );
}

class CameraSessionEnded extends CameraEvent {
  const CameraSessionEnded({
    required super.schemaVersion,
    required super.origin,
    required this.sessionId,
    required this.reason,
  });
  final String sessionId;
  final String reason;
  factory CameraSessionEnded.fromWire(
    Map<String, Object?> map,
    CameraEventOrigin origin,
  ) => CameraSessionEnded(
    schemaVersion: _int(map['schemaVersion']),
    origin: origin,
    sessionId: _string(map['sessionId']),
    reason: _string(map['reason']),
  );
}

/// Idempotent event/photo reconciliation without creating a RacePassage.
class CameraSession {
  final Map<String, CameraCrossingEvent> _crossings = {};
  final Map<String, Map<String, CameraPhotoReference>>
  _photosWaitingForCrossing = {};
  final Map<String, List<CameraPhotoReference>> _photosByEvent = {};

  List<CameraCrossingEvent> get crossings => List.unmodifiable(
    _crossings.values.toList()
      ..sort((a, b) => a.sequenceNumber.compareTo(b.sequenceNumber)),
  );

  void clear() {
    _crossings.clear();
    _photosWaitingForCrossing.clear();
    _photosByEvent.clear();
  }

  void ingest(CameraEvent event) {
    if (event is CameraCrossingEvent) {
      if (_crossings.containsKey(event.eventId)) return;
      final attached = <String, CameraPhotoReference>{
        for (final photo in event.photoReferences) photo.photoId: photo,
        ...?_photosWaitingForCrossing.remove(event.eventId),
      };
      _photosByEvent[event.eventId] = attached.values.toList();
      _crossings[event.eventId] = event.copyWithPhotos(
        _photosByEvent[event.eventId]!,
      );
    } else if (event is CameraPhotoAvailable) {
      final existing = _crossings[event.eventId];
      if (existing == null) {
        _photosWaitingForCrossing.putIfAbsent(
          event.eventId,
          () => {},
        )[event.photo.photoId] = event.photo;
        return;
      }
      final photos = _photosByEvent.putIfAbsent(event.eventId, () => []);
      if (photos.any((photo) => photo.photoId == event.photo.photoId)) return;
      photos.add(event.photo);
      _crossings[event.eventId] = existing.copyWithPhotos(photos);
    }
  }
}

Map<String, Object?> _map(Object? value) {
  if (value is Map) return value.map((key, item) => MapEntry('$key', item));
  throw FormatException('Expected a map, got ${value.runtimeType}');
}

List<Object?> _list(Object? value) =>
    value is List ? value.cast<Object?>() : const [];
List<String> _stringList(Object? value) =>
    _list(value).map(_string).toList(growable: false);
String _string(Object? value) => value is String ? value : '';
int _int(Object? value) =>
    value is num ? value.toInt() : int.tryParse('$value') ?? 0;
double _double(Object? value) =>
    value is num ? value.toDouble() : double.tryParse('$value') ?? 0;
double? _doubleOrNull(Object? value) => value is num ? value.toDouble() : null;
BigInt? _bigInt(Object? value) =>
    value == null ? null : BigInt.tryParse('$value');
CameraOperationStatus _operationStatus(Object? value) => switch ('$value') {
  'OK' => CameraOperationStatus.ok,
  'UNAVAILABLE' => CameraOperationStatus.unavailable,
  'NOT_IMPLEMENTED' => CameraOperationStatus.notImplemented,
  'INVALID_CONFIGURATION' => CameraOperationStatus.invalidConfiguration,
  _ => CameraOperationStatus.error,
};
