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

  Future<Race> startRace(int id) async {
    final startedAt = DateTime.now().toUtc();
    final changed = await _database.update(
      'races',
      {
        'status': RaceStatus.running.name,
        'started_at': startedAt.toIso8601String(),
      },
      where: 'id = ? AND status = ?',
      whereArgs: [id, RaceStatus.notStarted.name],
    );
    if (changed == 0) {
      throw StateError('La gara $id non esiste o è già stata avviata.');
    }
    return (await getRace(id))!;
  }

  Future<Race> finishRace(int id) async {
    final finishedAt = DateTime.now().toUtc();
    final changed = await _database.update(
      'races',
      {
        'status': RaceStatus.finished.name,
        'finished_at': finishedAt.toIso8601String(),
      },
      where: 'id = ? AND status = ?',
      whereArgs: [id, RaceStatus.running.name],
    );
    if (changed == 0) {
      throw StateError('La gara $id non esiste o non è in corso.');
    }
    return (await getRace(id))!;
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
      startedAt: row['started_at'] == null
          ? null
          : DateTime.parse(row['started_at']! as String),
      finishedAt: row['finished_at'] == null
          ? null
          : DateTime.parse(row['finished_at']! as String),
    );
  }
}
