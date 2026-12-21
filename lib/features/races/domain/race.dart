import 'race_configuration.dart';

enum RaceStatus { notStarted, running, finished, cancelled }

class Race {
  const Race({
    required this.id,
    required this.name,
    required this.date,
    required this.type,
    required this.distanceKm,
    required this.mode,
    required this.durationHours,
    required this.captureMode,
    required this.status,
    required this.createdAt,
    this.startedAt,
    this.finishedAt,
  });

  final int id;
  final String name;
  final DateTime? date;
  final RaceType type;
  final double distanceKm;
  final RaceMode mode;
  final int? durationHours;
  final CaptureMode captureMode;
  final RaceStatus status;
  final DateTime createdAt;
  final DateTime? startedAt;
  final DateTime? finishedAt;
}
