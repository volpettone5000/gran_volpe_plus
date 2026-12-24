import 'dart:collection';
import 'dart:typed_data';

import 'package:camera/camera.dart';

class SpikePlane {
  const SpikePlane({
    required this.bytes,
    required this.bytesPerRow,
    required this.bytesPerPixel,
  });

  final Uint8List bytes;
  final int bytesPerRow;
  final int bytesPerPixel;
}

class SpikeFrame {
  const SpikeFrame({
    required this.timestampUs,
    required this.width,
    required this.height,
    required this.format,
    required this.planes,
  });

  final int timestampUs;
  final int width;
  final int height;
  final ImageFormatGroup format;
  final List<SpikePlane> planes;
  int get byteLength => planes.fold(0, (sum, p) => sum + p.bytes.length);

  static SpikeFrame copyOf(
    CameraImage image,
    int timestampUs, {
    required bool lumaOnly,
  }) {
    final count = lumaOnly ? 1 : image.planes.length;
    return SpikeFrame(
      timestampUs: timestampUs,
      width: image.width,
      height: image.height,
      format: image.format.group,
      planes: List.unmodifiable(
        List.generate(count, (i) {
          final plane = image.planes[i];
          return SpikePlane(
            bytes: Uint8List.fromList(plane.bytes),
            bytesPerRow: plane.bytesPerRow,
            bytesPerPixel: plane.bytesPerPixel ?? 1,
          );
        }),
      ),
    );
  }
}

class FrameRingBuffer {
  FrameRingBuffer({required this.durationUs, required this.maxMemoryBytes});

  final int durationUs;
  final int maxMemoryBytes;
  final ListQueue<SpikeFrame> _frames = ListQueue();
  int memoryBytes = 0;
  int replacedFrames = 0;
  int rejectedFrames = 0;

  int get length => _frames.length;
  int get coveredDurationUs => _frames.length < 2
      ? 0
      : _frames.last.timestampUs - _frames.first.timestampUs;

  void clear() {
    _frames.clear();
    memoryBytes = 0;
    replacedFrames = 0;
    rejectedFrames = 0;
  }

  bool add(SpikeFrame frame) {
    if (frame.byteLength > maxMemoryBytes) {
      rejectedFrames++;
      return false;
    }
    while (_frames.isNotEmpty &&
        (frame.timestampUs - _frames.first.timestampUs > durationUs ||
            memoryBytes + frame.byteLength > maxMemoryBytes)) {
      _removeFirst();
      replacedFrames++;
    }
    _frames.addLast(frame);
    memoryBytes += frame.byteLength;
    return true;
  }

  SpikeFrame? closestTo(int targetUs) {
    if (_frames.isEmpty) return null;
    SpikeFrame best = _frames.first;
    var distance = (best.timestampUs - targetUs).abs();
    for (final frame in _frames.skip(1)) {
      final nextDistance = (frame.timestampUs - targetUs).abs();
      if (nextDistance < distance) {
        best = frame;
        distance = nextDistance;
      }
    }
    return best;
  }

  void _removeFirst() => memoryBytes -= _frames.removeFirst().byteLength;
}
