import 'dart:typed_data';

import 'package:camera/camera.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:image/image.dart' as img;

import '../../../tool/camera_stream_spike/frame_codec.dart';
import '../../../tool/camera_stream_spike/frame_ring_buffer.dart';

void main() {
  test('converts a YUV420 frame to a decodable JPEG off-isolate', () async {
    final frame = SpikeFrame(
      timestampUs: 100,
      width: 2,
      height: 2,
      format: ImageFormatGroup.yuv420,
      planes: [
        SpikePlane(
          bytes: Uint8List.fromList([80, 80, 80, 80]),
          bytesPerRow: 2,
          bytesPerPixel: 1,
        ),
        SpikePlane(
          bytes: Uint8List.fromList([128]),
          bytesPerRow: 1,
          bytesPerPixel: 1,
        ),
        SpikePlane(
          bytes: Uint8List.fromList([128]),
          bytesPerRow: 1,
          bytesPerPixel: 1,
        ),
      ],
    );
    final encoded = await encodeSpikeFrame(frame, rotationDegrees: 0);
    final decoded = img.decodeJpg(encoded.bytes)!;
    expect(decoded.width, 2);
    expect(decoded.height, 2);
    expect(encoded.conversionUs, greaterThanOrEqualTo(0));
    expect(encoded.jpegUs, greaterThanOrEqualTo(0));
  });

  test(
    'converts a packed NV21 frame using its Y and interleaved VU bytes',
    () async {
      final frame = SpikeFrame(
        timestampUs: 200,
        width: 2,
        height: 2,
        format: ImageFormatGroup.nv21,
        planes: [
          SpikePlane(
            bytes: Uint8List.fromList([80, 80, 80, 80, 128, 128]),
            bytesPerRow: 2,
            bytesPerPixel: 1,
          ),
        ],
      );
      final encoded = await encodeSpikeFrame(frame, rotationDegrees: 0);
      final decoded = img.decodeJpg(encoded.bytes)!;
      expect(decoded.width, 2);
      expect(decoded.height, 2);
    },
  );
}
