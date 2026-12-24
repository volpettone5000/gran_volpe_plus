import 'dart:collection';

class StreamStatistics {
  static const int maxRetainedIntervals = 20000;

  int? _startedAtUs;
  int _received = 0;
  int _processed = 0;
  int _applicationDrops = 0;
  int? _lastReceivedAtUs;
  int _intervalTotalUs = 0;
  int _intervalCount = 0;
  int? _minimumIntervalUs;
  int? _maximumIntervalUs;
  int _processingTotalUs = 0;
  int _processingMaximumUs = 0;
  final ListQueue<int> _intervalWindow = ListQueue<int>();

  void reset(int nowUs) {
    _startedAtUs = nowUs;
    _received = 0;
    _processed = 0;
    _applicationDrops = 0;
    _lastReceivedAtUs = null;
    _intervalTotalUs = 0;
    _intervalCount = 0;
    _minimumIntervalUs = null;
    _maximumIntervalUs = null;
    _processingTotalUs = 0;
    _processingMaximumUs = 0;
    _intervalWindow.clear();
  }

  void receivedAt(int timestampUs) {
    _startedAtUs ??= timestampUs;
    _received++;
    final previous = _lastReceivedAtUs;
    _lastReceivedAtUs = timestampUs;
    if (previous == null || timestampUs < previous) return;
    final interval = timestampUs - previous;
    _intervalTotalUs += interval;
    _intervalCount++;
    _minimumIntervalUs =
        _minimumIntervalUs == null || interval < _minimumIntervalUs!
        ? interval
        : _minimumIntervalUs;
    _maximumIntervalUs =
        _maximumIntervalUs == null || interval > _maximumIntervalUs!
        ? interval
        : _maximumIntervalUs;
    _intervalWindow.addLast(interval);
    if (_intervalWindow.length > maxRetainedIntervals) {
      _intervalWindow.removeFirst();
    }
  }

  void processed(Duration duration) {
    _processed++;
    final elapsed = duration.inMicroseconds;
    _processingTotalUs += elapsed;
    if (elapsed > _processingMaximumUs) _processingMaximumUs = elapsed;
  }

  void droppedByApplication() => _applicationDrops++;

  StreamStatisticsSnapshot snapshot(int nowUs) {
    final startedAt = _startedAtUs;
    final durationUs = startedAt == null || nowUs < startedAt
        ? 0
        : nowUs - startedAt;
    final sortedIntervals = _intervalWindow.toList()..sort();
    final seconds = durationUs / Duration.microsecondsPerSecond;
    return StreamStatisticsSnapshot(
      receivedFrames: _received,
      processedFrames: _processed,
      applicationDroppedFrames: _applicationDrops,
      durationUs: durationUs,
      receivedFps: seconds <= 0 ? 0 : _received / seconds,
      processedFps: seconds <= 0 ? 0 : _processed / seconds,
      meanIntervalUs: _intervalCount == 0
          ? null
          : _intervalTotalUs / _intervalCount,
      minimumIntervalUs: _minimumIntervalUs,
      maximumIntervalUs: _maximumIntervalUs,
      p50IntervalUs: _percentile(sortedIntervals, .50),
      p95IntervalUs: _percentile(sortedIntervals, .95),
      p99IntervalUs: _percentile(sortedIntervals, .99),
      meanProcessingUs: _processed == 0
          ? null
          : _processingTotalUs / _processed,
      maximumProcessingUs: _processed == 0 ? null : _processingMaximumUs,
      intervalSamples: sortedIntervals.length,
    );
  }

  static double? _percentile(List<int> sorted, double percentile) {
    if (sorted.isEmpty) return null;
    final index = ((sorted.length - 1) * percentile).round();
    return sorted[index].toDouble();
  }
}

class StreamStatisticsSnapshot {
  const StreamStatisticsSnapshot({
    required this.receivedFrames,
    required this.processedFrames,
    required this.applicationDroppedFrames,
    required this.durationUs,
    required this.receivedFps,
    required this.processedFps,
    required this.meanIntervalUs,
    required this.minimumIntervalUs,
    required this.maximumIntervalUs,
    required this.p50IntervalUs,
    required this.p95IntervalUs,
    required this.p99IntervalUs,
    required this.meanProcessingUs,
    required this.maximumProcessingUs,
    required this.intervalSamples,
  });

  final int receivedFrames;
  final int processedFrames;
  final int applicationDroppedFrames;
  final int durationUs;
  final double receivedFps;
  final double processedFps;
  final double? meanIntervalUs;
  final int? minimumIntervalUs;
  final int? maximumIntervalUs;
  final double? p50IntervalUs;
  final double? p95IntervalUs;
  final double? p99IntervalUs;
  final double? meanProcessingUs;
  final int? maximumProcessingUs;
  final int intervalSamples;
}
