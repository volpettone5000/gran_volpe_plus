import '../domain/capture_contracts.dart';
import 'capture_performance_diagnostics.dart';

abstract interface class CaptureArchive {
  Future<CaptureOutboxEntry> save(CapturedPhoto photo);
}

class CaptureArchiveException implements Exception {
  const CaptureArchiveException({required this.photo, required this.cause});

  final CapturedPhoto photo;
  final Object cause;

  @override
  String toString() => cause.toString();
}

class ManualCaptureTrigger implements CaptureTrigger {
  const ManualCaptureTrigger();

  @override
  CaptureRequest createRequest(DateTime triggeredAt) => CaptureRequest(
    trigger: CaptureTriggerKind.manual,
    triggeredAt: triggeredAt,
  );
}

class CaptureCoordinator {
  CaptureCoordinator({
    required this.source,
    required this.archive,
    DateTime Function()? clock,
  }) : _clock = clock ?? DateTime.now;

  final CaptureSource source;
  final CaptureArchive archive;
  final DateTime Function() _clock;
  final CapturePerformanceDiagnostics _diagnostics =
      CapturePerformanceDiagnostics.instance;
  bool _capturing = false;

  Future<List<CaptureOutboxEntry>> capture(CaptureTrigger trigger) async {
    if (_capturing) {
      throw StateError('A capture is already in progress.');
    }

    _capturing = true;
    try {
      final request = trigger.createRequest(_clock().toUtc());
      final archived = <CaptureOutboxEntry>[];
      await for (final photo in source.capture(request)) {
        final archiveWatch = Stopwatch()..start();
        try {
          archived.add(await archive.save(photo));
        } on Object catch (error) {
          throw CaptureArchiveException(photo: photo, cause: error);
        } finally {
          _diagnostics.record('local_archive_ms', archiveWatch.elapsed);
        }
      }
      if (archived.isEmpty) {
        throw StateError('The capture source returned no photographs.');
      }
      return List.unmodifiable(archived);
    } finally {
      _capturing = false;
    }
  }

  Future<CaptureOutboxEntry> savePhoto(CapturedPhoto photo) async {
    if (_capturing) {
      throw StateError('A capture is already in progress.');
    }

    _capturing = true;
    final archiveWatch = Stopwatch()..start();
    try {
      return await archive.save(photo);
    } finally {
      _diagnostics.record('local_archive_ms', archiveWatch.elapsed);
      _capturing = false;
    }
  }
}
