import 'package:flutter_test/flutter_test.dart';

import '../../../tool/camera_stream_spike/stream_statistics.dart';

void main() {
  test('tracks callback intervals, FPS, percentiles and app drops', () {
    final stats = StreamStatistics()..reset(0);
    for (var i = 0; i < 10; i++) {
      stats.receivedAt(i * 10000);
      stats.processed(const Duration(milliseconds: 2));
    }
    stats.droppedByApplication();
    final value = stats.snapshot(100000);
    expect(value.receivedFrames, 10);
    expect(value.processedFrames, 10);
    expect(value.applicationDroppedFrames, 1);
    expect(value.receivedFps, 100);
    expect(value.meanIntervalUs, 10000);
    expect(value.p50IntervalUs, 10000);
    expect(value.maximumProcessingUs, 2000);
  });
}
