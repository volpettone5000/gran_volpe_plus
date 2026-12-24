import 'dart:typed_data';

import 'package:camera/camera.dart';
import 'package:flutter_test/flutter_test.dart';

import '../../../tool/camera_stream_spike/frame_ring_buffer.dart';

SpikeFrame frame(int timestamp, int size) => SpikeFrame(
  timestampUs: timestamp,
  width: size,
  height: 1,
  format: ImageFormatGroup.yuv420,
  planes: [
    SpikePlane(bytes: Uint8List(size), bytesPerRow: size, bytesPerPixel: 1),
  ],
);

void main() {
  test('evicts by duration and selects the nearest available timestamp', () {
    final ring = FrameRingBuffer(durationUs: 1000, maxMemoryBytes: 100);
    ring.add(frame(0, 10));
    ring.add(frame(500, 10));
    ring.add(frame(1100, 10));
    expect(ring.length, 2);
    expect(ring.coveredDurationUs, 600);
    expect(ring.replacedFrames, 1);
    expect(ring.closestTo(900)?.timestampUs, 1100);
    expect(ring.memoryBytes, 20);
  });

  test('enforces memory cap and rejects frames larger than the cap', () {
    final ring = FrameRingBuffer(durationUs: 100000, maxMemoryBytes: 20);
    expect(ring.add(frame(0, 12)), isTrue);
    expect(ring.add(frame(1, 12)), isTrue);
    expect(ring.memoryBytes, 12);
    expect(ring.add(frame(2, 21)), isFalse);
    expect(ring.rejectedFrames, 1);
    expect(ring.replacedFrames, 1);
  });
}
