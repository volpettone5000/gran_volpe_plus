import 'dart:async';

import 'package:flutter_test/flutter_test.dart';

import '../../../tool/camera_stream_spike/serial_camera_operations.dart';

void main() {
  test(
    'camera lifecycle operations run serially after async completion',
    () async {
      final queue = SerialCameraOperations();
      final events = <String>[];
      final gate = Completer<void>();
      final start = queue.run(() async {
        events.add('start');
        await gate.future;
        events.add('started');
      });
      final stop = queue.run(() async => events.add('stop'));
      await Future<void>.delayed(Duration.zero);
      expect(events, ['start']);
      gate.complete();
      await Future.wait([start, stop]);
      expect(events, ['start', 'started', 'stop']);
    },
  );
}
