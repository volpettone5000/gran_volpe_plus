import 'package:sqflite/sqflite.dart';

import '../domain/race.dart';
import '../domain/race_configuration.dart';

class RaceLocalDataSource {
  const RaceLocalDataSource(this._database);

  final Database _database;

  Future<Race> createRace(RaceConfiguration configuration) async {
    final createdAt = DateTime.now().toUtc();
    final id = await _database.insert('races', {
      'name': configuration.name,
      'race_date': configuration.date?.toIso8601String(),
      'type': configuration.type.name,
      'distance_km': configuration.distanceKm,
      'mode': configuration.mode.name,
      'duration_hours': configuration.durationHours,
      'capture_mode': configuration.captureMode.name,
      'status': RaceStatus.notStarted.name,
      'created_at': createdAt.toIso8601String(),
    });

    return Race(
      id: id,
      name: configuration.name,
      date: configuration.date,
      type: configuration.type,
      distanceKm: configuration.distanceKm,
      mode: configuration.mode,
      durationHours: configuration.durationHours,
      captureMode: configuration.captureMode,
      status: RaceStatus.notStarted,
      createdAt: createdAt,
    );
  }

  Future<Race?> getRace(int id) async {
    final rows = await _database.query(
      'races',
      where: 'id = ?',
      whereArgs: [id],
      limit: 1,
    );
    return rows.isEmpty ? null : _fromRow(rows.single);
  }

  Future<List<Race>> getRaces() async {
    final rows = await _database.query('races', orderBy: 'created_at DESC');
    return rows.map(_fromRow).toList(growable: false);
  }

  Race _fromRow(Map<String, Object?> row) {
    return Race(
      id: row['id']! as int,
      name: row['name']! as String,
      date: row['race_date'] == null
          ? null
          : DateTime.parse(row['race_date']! as String),
      type: RaceType.values.byName(row['type']! as String),
      distanceKm: (row['distance_km']! as num).toDouble(),
      mode: RaceMode.values.byName(row['mode']! as String),
      durationHours: row['duration_hours'] as int?,
      captureMode: CaptureMode.values.byName(row['capture_mode']! as String),
      status: RaceStatus.values.byName(row['status']! as String),
      createdAt: DateTime.parse(row['created_at']! as String),
    );
  }
}
