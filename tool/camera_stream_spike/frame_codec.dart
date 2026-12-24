import 'dart:isolate';
import 'dart:typed_data';

import 'package:image/image.dart' as img;

import 'frame_ring_buffer.dart';

class EncodedSpikeFrame {
  const EncodedSpikeFrame(
    this.bytes,
    this.transferUs,
    this.conversionUs,
    this.jpegUs,
  );
  final Uint8List bytes;
  final int transferUs;
  final int conversionUs;
  final int jpegUs;
}

Future<EncodedSpikeFrame> encodeSpikeFrame(
  SpikeFrame frame, {
  required int rotationDegrees,
}) async {
  final transferWatch = Stopwatch()..start();
  final payload = <String, Object>{
    'width': frame.width,
    'height': frame.height,
    'format': frame.format.name,
    'rotation': rotationDegrees,
    'planes': frame.planes
        .map(
          (p) => <Object>[
            TransferableTypedData.fromList([p.bytes]),
            p.bytesPerRow,
            p.bytesPerPixel,
          ],
        )
        .toList(),
  };
  final transferUs = transferWatch.elapsedMicroseconds;
  final encoded = await Isolate.run(() => _encode(payload));
  return EncodedSpikeFrame(
    encoded.bytes,
    transferUs,
    encoded.conversionUs,
    encoded.jpegUs,
  );
}

EncodedSpikeFrame _encode(Map<String, Object> input) {
  final width = input['width']! as int;
  final height = input['height']! as int;
  final format = input['format']! as String;
  final planes = (input['planes']! as List).map((value) {
    final values = value as List;
    return (
      (values[0] as TransferableTypedData).materialize().asUint8List(),
      values[1] as int,
      values[2] as int,
    );
  }).toList();
  final conversionWatch = Stopwatch()..start();
  final output = img.Image(width: width, height: height);
  final yPlane = planes[0].$1;
  for (var y = 0; y < height; y++) {
    for (var x = 0; x < width; x++) {
      final yy = yPlane[y * planes[0].$2 + x * planes[0].$3];
      int u;
      int v;
      if (format.toLowerCase() == 'nv21') {
        final index = width * height + (y >> 1) * planes[0].$2 + (x & ~1);
        v = planes[0].$1[index];
        u = planes[0].$1[index + 1];
      } else {
        u = planes[1].$1[(y >> 1) * planes[1].$2 + (x >> 1) * planes[1].$3];
        v = planes[2].$1[(y >> 1) * planes[2].$2 + (x >> 1) * planes[2].$3];
      }
      final c = yy - 16;
      final d = u - 128;
      final e = v - 128;
      output.setPixelRgb(
        x,
        y,
        ((298 * c + 409 * e + 128) >> 8).clamp(0, 255),
        ((298 * c - 100 * d - 208 * e + 128) >> 8).clamp(0, 255),
        ((298 * c + 516 * d + 128) >> 8).clamp(0, 255),
      );
    }
  }
  final conversionUs = conversionWatch.elapsedMicroseconds;
  final rotation = (input['rotation']! as int) % 360;
  final oriented = rotation == 0
      ? output
      : img.copyRotate(output, angle: rotation);
  final jpegWatch = Stopwatch()..start();
  final bytes = img.encodeJpg(
    oriented,
    quality: 85,
    chroma: img.JpegChroma.yuv420,
  );
  return EncodedSpikeFrame(
    bytes,
    0,
    conversionUs,
    jpegWatch.elapsedMicroseconds,
  );
}
