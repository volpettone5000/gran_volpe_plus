import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_camera/gran_volpe_camera.dart';
import 'package:gran_volpe_camera/gran_volpe_camera_testing.dart';

void main() {
  test('crossing timestamps retain all 64 bits as BigInt', () {
    final event = CameraEvent.fromWire({
      'schemaVersion': 2,
      'type': 'crossingDetected',
      'origin': 'LIVE',
      'eventId': 'session:3',
      'sessionId': 'session',
      'deviceId': 'redmi-camera',
      'sequenceNumber': '3',
      'sourceTimestampNs': '9223372036854775000',
      'crossingTimestampNs': '9223372036854775111',
      'confirmationSensorTimestampNs': '9223372036854775222',
      'clockDomain': 'ANDROID_SENSOR_UNKNOWN',
      'confirmationElapsedRealtimeNs': '9223372036854775001',
      'estimatedUtcEpochMs': null,
      'timestampUncertaintyNs': null,
      'detector': 'SSD',
      'tracking': 'STANDARD',
      'trackIdTemporary': '8',
      'confidence': .8,
      'crossingPoint': {'x': .4, 'y': .75},
      'positionAlongSegment': .5,
      'geometricDirection': 'TOP_TO_BOTTOM',
      'predominantImageDirection': 'TOP_TO_BOTTOM',
      'classification': 'CONFIRMED_MOTION',
      'uncertaintyReason': null,
      'photoAvailability': 'PENDING',
      'photoReferences': const [],
      'engineVersion': '2.7-spike',
    }) as CameraCrossingEvent;

    expect(event.sourceTimestampNs, BigInt.parse('9223372036854775000'));
    expect(event.crossingTimestampNs, BigInt.parse('9223372036854775111'));
    expect(event.confirmationSensorTimestampNs, BigInt.parse('9223372036854775222'));
    expect(event.estimatedUtcEpochMs, isNull);
    expect(event.clockDomain, 'ANDROID_SENSOR_UNKNOWN');
  });

  test('photo update attaches to the earlier stable crossing ID', () {
    final session = CameraSession();
    final crossing = CameraEvent.fromWire(_crossingWire());
    session.ingest(crossing);
    expect(session.crossings.single.photoReferences, isEmpty);

    session.ingest(
      CameraEvent.fromWire({
        'schemaVersion': 2,
        'type': 'photoAvailable',
        'eventId': 'session:1',
        'origin': 'SIMULATED',
        'photo': {
          'photoId': 'photo-1',
          'eventId': 'session:1',
          'frameId': '64',
          'sensorTimestampNs': '9000000',
          'requestedOffsetMs': 0,
          'localReference': 'simulated://photo-1',
          'mimeType': 'image/jpeg',
          'simulated': true,
        },
      }),
    );

    expect(session.crossings.single.eventId, 'session:1');
    expect(session.crossings.single.photoReferences.single.photoId, 'photo-1');
    expect(session.crossings.single.photoReferences.single.simulated, isTrue);
  });

  test('out of order and duplicate messages reconcile idempotently', () {
    final session = CameraSession();
    session.ingest(
      CameraEvent.fromWire({
        'schemaVersion': 2,
        'type': 'photoAvailable',
        'eventId': 'session:1',
        'origin': 'SIMULATED',
        'photo': {
          'photoId': 'photo-1',
          'eventId': 'session:1',
          'frameId': '64',
          'sensorTimestampNs': '9000000',
          'requestedOffsetMs': 0,
          'localReference': 'simulated://photo-1',
          'mimeType': 'image/jpeg',
          'simulated': true,
        },
      }),
    );
    final event = CameraEvent.fromWire(_crossingWire());
    session.ingest(event);
    session.ingest(event);

    expect(session.crossings, hasLength(1));
    expect(session.crossings.single.photoReferences, hasLength(1));
  });

  test('consecutive diagnostic sessions clear prior crossing and photo state', () {
    final session = CameraSession();
    session.ingest(CameraEvent.fromWire(_crossingWire()));
    expect(session.crossings, hasLength(1));
    session.clear();
    expect(session.crossings, isEmpty);
    session.ingest(CameraEvent.fromWire({..._crossingWire(), 'eventId': 'next:1', 'sessionId': 'next'}));
    expect(session.crossings.single.sessionId, 'next');
  });

  test('simulated source is explicit and never starts a camera', () async {
    final engine = SimulatedCameraEngine(enabled: true);
    final eventFuture = engine.events.first;
    await engine.emitCrossing();
    final event = await eventFuture as CameraCrossingEvent;

    expect(event.origin, CameraEventOrigin.simulated);
    expect(event.estimatedUtcEpochMs, isNull);
    expect((await engine.start()).status, CameraOperationStatus.notImplemented);
    await engine.dispose();
  });
}

Map<String, Object?> _crossingWire() => {
  'schemaVersion': 2,
  'type': 'crossingDetected',
  'origin': 'SIMULATED',
  'eventId': 'session:1',
  'sessionId': 'session',
  'deviceId': 'android-local',
  'sequenceNumber': '1',
  'sourceTimestampNs': '9000000',
  'clockDomain': 'ANDROID_ELAPSED_REALTIME',
  'confirmationElapsedRealtimeNs': '9100000',
  'estimatedUtcEpochMs': null,
  'timestampUncertaintyNs': null,
  'detector': 'SIMULATED',
  'tracking': 'SIMULATED',
  'trackIdTemporary': '1',
  'confidence': .95,
  'crossingPoint': {'x': .5, 'y': .72},
  'positionAlongSegment': .5,
  'geometricDirection': 'TOP_TO_BOTTOM',
  'predominantImageDirection': 'TOP_TO_BOTTOM',
  'classification': 'UNCERTAIN',
  'uncertaintyReason': 'SIMULATED_TEST_EVENT',
  'photoAvailability': 'NOT_IMPLEMENTED',
  'photoReferences': const [],
  'engineVersion': 'bridge-0.1.0',
};
