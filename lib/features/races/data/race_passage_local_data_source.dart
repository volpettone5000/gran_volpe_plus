import 'package:sqflite/sqflite.dart';

import '../../athletes/domain/athlete.dart';
import '../domain/race.dart';
import '../domain/race_passage.dart';
import '../domain/race_passage_repository.dart';
import '../domain/race_participation.dart';

class RacePassageLocalDataSource {
  const RacePassageLocalDataSource(this._database);

  final Database _database;

  Future<List<RacePassage>> getPassages(int raceId, {int? limit}) async {
    if (limit != null && limit < 1) {
      throw ArgumentError.value(limit, 'limit', 'Deve essere almeno 1.');
    }
    final limitClause = limit == null ? '' : 'LIMIT ?';
    final arguments = <Object?>[raceId];
    if (limit != null) {
      arguments.add(limit);
    }
    final rows = await _database.rawQuery('''
      SELECT
        p.id AS passage_id,
        p.race_athlete_id,
        p.passage_number,
        p.recorded_at,
        p.source,
        p.corrected_recorded_at,
        p.corrected_at,
        p.cancelled_at,
        p.cancellation_reason,
        r.id AS race_id,
        r.athlete_id,
        r.bib_number,
        r.status AS participation_status,
        r.assigned_at,
        a.first_name,
        a.last_name,
        a.created_at AS athlete_created_at,
        a.archived_at AS athlete_archived_at,
        a.birth_year,
        a.team
      FROM race_passages p
      JOIN race_athletes r ON r.id = p.race_athlete_id
      JOIN athletes a ON a.id = r.athlete_id
      WHERE r.race_id = ?
      ORDER BY COALESCE(p.corrected_recorded_at, p.recorded_at) DESC, p.id DESC
      $limitClause
      ''', arguments);
    return rows.map(_fromRow).toList(growable: false);
  }

  Future<RacePassage> recordPassage({
    required int raceId,
    required String bibNumber,
    required DateTime capturedAt,
    required RacePassageSource source,
  }) async {
    final normalizedBib = bibNumber.trim();
    if (normalizedBib.isEmpty) {
      throw ArgumentError.value(
        bibNumber,
        'bibNumber',
        'Non può essere vuoto.',
      );
    }

    return _database.transaction((transaction) async {
      final races = await transaction.query(
        'races',
        columns: ['status'],
        where: 'id = ?',
        whereArgs: [raceId],
        limit: 1,
      );
      if (races.isEmpty || races.single['status'] != RaceStatus.running.name) {
        throw StateError('La gara non è in corso.');
      }

      final registrations = await transaction.query(
        'race_athletes',
        where: 'race_id = ? AND bib_number = ? AND status = ?',
        whereArgs: [raceId, normalizedBib, ParticipationStatus.registered.name],
        limit: 1,
      );
      if (registrations.isEmpty) {
        throw UnregisteredBibNumberException(normalizedBib);
      }
      final participationId = registrations.single['id']! as int;
      final nextPassageNumbers = await transaction.rawQuery(
        'SELECT COALESCE(MAX(passage_number), 0) + 1 AS next_number '
        'FROM race_passages WHERE race_athlete_id = ?',
        [participationId],
      );
      final nextPassageNumber = Sqflite.firstIntValue(nextPassageNumbers) ?? 1;
      final id = await transaction.insert('race_passages', {
        'race_athlete_id': participationId,
        'passage_number': nextPassageNumber,
        'recorded_at': capturedAt.toUtc().toIso8601String(),
        'source': source.name,
      });
      return _getPassage(transaction, id);
    });
  }

  Future<RacePassage> correctPassage({
    required int passageId,
    required DateTime correctedRecordedAt,
    String? reason,
  }) async {
    return _database.transaction((transaction) async {
      final rows = await transaction.query(
        'race_passages',
        where: 'id = ? AND cancelled_at IS NULL',
        whereArgs: [passageId],
        limit: 1,
      );
      if (rows.isEmpty) {
        throw StateError('Passaggio $passageId non trovato o annullato.');
      }

      final row = rows.single;
      final previousRecordedAt = DateTime.parse(
        (row['corrected_recorded_at'] ?? row['recorded_at'])! as String,
      );
      final correctedAt = DateTime.now().toUtc();
      final correctedTime = correctedRecordedAt.toUtc();
      await transaction.insert('race_passage_corrections', {
        'race_passage_id': passageId,
        'previous_recorded_at': previousRecordedAt.toIso8601String(),
        'corrected_recorded_at': correctedTime.toIso8601String(),
        'corrected_at': correctedAt.toIso8601String(),
        'reason': _normalizeReason(reason),
      });
      await transaction.update(
        'race_passages',
        {
          'corrected_recorded_at': correctedTime.toIso8601String(),
          'corrected_at': correctedAt.toIso8601String(),
        },
        where: 'id = ? AND cancelled_at IS NULL',
        whereArgs: [passageId],
      );
      return _getPassage(transaction, passageId);
    });
  }

  Future<RacePassage> reassignPassage({
    required int passageId,
    required String newBibNumber,
  }) async {
    final normalizedBib = newBibNumber.trim();
    if (normalizedBib.isEmpty) {
      throw ArgumentError.value(
        newBibNumber,
        'newBibNumber',
        'Non può essere vuoto.',
      );
    }

    return _database.transaction((transaction) async {
      final passageRows = await transaction.rawQuery(
        '''
        SELECT
          p.id AS passage_id,
          p.race_athlete_id AS previous_race_athlete_id,
          p.passage_number AS previous_passage_number,
          r.race_id,
          r.athlete_id AS previous_athlete_id,
          r.bib_number AS previous_bib_number,
          previous_athlete.first_name AS previous_first_name,
          previous_athlete.last_name AS previous_last_name
        FROM race_passages p
        JOIN race_athletes r ON r.id = p.race_athlete_id
        JOIN athletes previous_athlete ON previous_athlete.id = r.athlete_id
        WHERE p.id = ? AND p.cancelled_at IS NULL
        ''',
        [passageId],
      );
      if (passageRows.isEmpty) {
        throw StateError('Passaggio $passageId non trovato o annullato.');
      }

      final passageRow = passageRows.single;
      final raceId = passageRow['race_id']! as int;
      final targetRows = await transaction.rawQuery(
        '''
        SELECT
          target.id AS new_race_athlete_id,
          target.athlete_id AS new_athlete_id,
          target.bib_number AS new_bib_number,
          new_athlete.first_name AS new_first_name,
          new_athlete.last_name AS new_last_name
        FROM race_athletes target
        JOIN athletes new_athlete ON new_athlete.id = target.athlete_id
        WHERE target.race_id = ?
          AND target.bib_number = ?
          AND target.status = ?
        ''',
        [raceId, normalizedBib, ParticipationStatus.registered.name],
      );
      if (targetRows.isEmpty) {
        throw UnregisteredBibNumberException(normalizedBib);
      }
      if (targetRows.length > 1) {
        throw StateError(
          'Il pettorale $normalizedBib non identifica un’iscrizione univoca.',
        );
      }

      final targetRow = targetRows.single;
      final newParticipationId = targetRow['new_race_athlete_id']! as int;
      final previousParticipationId =
          passageRow['previous_race_athlete_id']! as int;
      if (newParticipationId == previousParticipationId) {
        return _getPassage(transaction, passageId);
      }

      final nextPassageNumbers = await transaction.rawQuery(
        'SELECT COALESCE(MAX(passage_number), 0) + 1 AS next_number '
        'FROM race_passages WHERE race_athlete_id = ?',
        [newParticipationId],
      );
      final newPassageNumber = Sqflite.firstIntValue(nextPassageNumbers) ?? 1;
      final correctedAt = DateTime.now().toUtc();
      final previousAthleteName =
          '${passageRow['previous_first_name']} '
          '${passageRow['previous_last_name']}';
      final newAthleteName =
          '${targetRow['new_first_name']} ${targetRow['new_last_name']}';

      await transaction.insert('race_passage_attribution_corrections', {
        'race_passage_id': passageId,
        'previous_race_athlete_id': previousParticipationId,
        'new_race_athlete_id': newParticipationId,
        'previous_athlete_id': passageRow['previous_athlete_id'],
        'new_athlete_id': targetRow['new_athlete_id'],
        'previous_athlete_name': previousAthleteName,
        'new_athlete_name': newAthleteName,
        'previous_bib_number': passageRow['previous_bib_number'],
        'new_bib_number': targetRow['new_bib_number'],
        'previous_passage_number': passageRow['previous_passage_number'],
        'new_passage_number': newPassageNumber,
        'corrected_at': correctedAt.toIso8601String(),
      });

      final changed = await transaction.update(
        'race_passages',
        {
          'race_athlete_id': newParticipationId,
          'passage_number': newPassageNumber,
        },
        where: 'id = ? AND cancelled_at IS NULL',
        whereArgs: [passageId],
      );
      if (changed != 1) {
        throw StateError('Passaggio $passageId non trovato o annullato.');
      }
      return _getPassage(transaction, passageId);
    });
  }

  Future<List<RacePassageCorrection>> getCorrectionHistory(
    int passageId,
  ) async {
    final rows = await _database.query(
      'race_passage_corrections',
      where: 'race_passage_id = ?',
      whereArgs: [passageId],
      orderBy: 'corrected_at, id',
    );
    return rows
        .map(
          (row) => RacePassageCorrection(
            id: row['id']! as int,
            passageId: row['race_passage_id']! as int,
            previousRecordedAt: DateTime.parse(
              row['previous_recorded_at']! as String,
            ),
            correctedRecordedAt: DateTime.parse(
              row['corrected_recorded_at']! as String,
            ),
            correctedAt: DateTime.parse(row['corrected_at']! as String),
            reason: row['reason'] as String?,
          ),
        )
        .toList(growable: false);
  }

  Future<List<RacePassageAttributionCorrection>>
  getAttributionCorrectionHistory(int passageId) async {
    final rows = await _database.query(
      'race_passage_attribution_corrections',
      where: 'race_passage_id = ?',
      whereArgs: [passageId],
      orderBy: 'corrected_at, id',
    );
    return rows
        .map(
          (row) => RacePassageAttributionCorrection(
            id: row['id']! as int,
            passageId: row['race_passage_id']! as int,
            previousParticipationId: row['previous_race_athlete_id']! as int,
            newParticipationId: row['new_race_athlete_id']! as int,
            previousAthleteId: row['previous_athlete_id']! as int,
            newAthleteId: row['new_athlete_id']! as int,
            previousAthleteName: row['previous_athlete_name']! as String,
            newAthleteName: row['new_athlete_name']! as String,
            previousBibNumber: row['previous_bib_number']! as String,
            newBibNumber: row['new_bib_number']! as String,
            previousPassageNumber: row['previous_passage_number']! as int,
            newPassageNumber: row['new_passage_number']! as int,
            correctedAt: DateTime.parse(row['corrected_at']! as String),
          ),
        )
        .toList(growable: false);
  }

  Future<RacePassage> cancelPassage({
    required int passageId,
    String? reason,
  }) async {
    final cancelledAt = DateTime.now().toUtc();
    final changed = await _database.update(
      'race_passages',
      {
        'cancelled_at': cancelledAt.toIso8601String(),
        'cancellation_reason': _normalizeReason(reason),
      },
      where: 'id = ? AND cancelled_at IS NULL',
      whereArgs: [passageId],
    );
    if (changed == 0) {
      throw StateError('Passaggio $passageId non trovato o già annullato.');
    }
    return _getPassage(_database, passageId);
  }

  Future<int> countActivePassages(int raceId) async {
    final result = await _database.rawQuery(
      'SELECT COUNT(*) AS count FROM race_passages p '
      'JOIN race_athletes r ON r.id = p.race_athlete_id '
      'WHERE r.race_id = ? AND p.cancelled_at IS NULL',
      [raceId],
    );
    return Sqflite.firstIntValue(result) ?? 0;
  }

  Future<RacePassage> _getPassage(DatabaseExecutor database, int id) async {
    final rows = await database.rawQuery(
      '''
      SELECT
        p.id AS passage_id,
        p.race_athlete_id,
        p.passage_number,
        p.recorded_at,
        p.source,
        p.corrected_recorded_at,
        p.corrected_at,
        p.cancelled_at,
        p.cancellation_reason,
        r.id AS race_id,
        r.athlete_id,
        r.bib_number,
        r.status AS participation_status,
        r.assigned_at,
        a.first_name,
        a.last_name,
        a.created_at AS athlete_created_at,
        a.archived_at AS athlete_archived_at,
        a.birth_year,
        a.team
      FROM race_passages p
      JOIN race_athletes r ON r.id = p.race_athlete_id
      JOIN athletes a ON a.id = r.athlete_id
      WHERE p.id = ?
      ''',
      [id],
    );
    if (rows.isEmpty) {
      throw StateError('Passaggio $id non trovato.');
    }
    return _fromRow(rows.single);
  }

  RacePassage _fromRow(Map<String, Object?> row) {
    final athlete = Athlete(
      id: row['athlete_id']! as int,
      firstName: row['first_name']! as String,
      lastName: row['last_name']! as String,
      createdAt: DateTime.parse(row['athlete_created_at']! as String),
      archivedAt: row['athlete_archived_at'] == null
          ? null
          : DateTime.parse(row['athlete_archived_at']! as String),
      birthYear: row['birth_year'] as int?,
      team: row['team'] as String?,
    );
    final participation = RaceParticipation(
      id: row['race_athlete_id']! as int,
      raceId: row['race_id']! as int,
      athleteId: row['athlete_id']! as int,
      bibNumber: row['bib_number']! as String,
      status: ParticipationStatus.values.byName(
        row['participation_status']! as String,
      ),
      assignedAt: DateTime.parse(row['assigned_at']! as String),
    );
    return RacePassage(
      id: row['passage_id']! as int,
      participant: RaceParticipant(
        athlete: athlete,
        participation: participation,
      ),
      passageNumber: row['passage_number']! as int,
      recordedAt: DateTime.parse(row['recorded_at']! as String),
      source: RacePassageSource.values.byName(row['source']! as String),
      correctedRecordedAt: row['corrected_recorded_at'] == null
          ? null
          : DateTime.parse(row['corrected_recorded_at']! as String),
      correctedAt: row['corrected_at'] == null
          ? null
          : DateTime.parse(row['corrected_at']! as String),
      cancelledAt: row['cancelled_at'] == null
          ? null
          : DateTime.parse(row['cancelled_at']! as String),
      cancellationReason: row['cancellation_reason'] as String?,
    );
  }

  String? _normalizeReason(String? reason) {
    final normalized = reason?.trim();
    return normalized == null || normalized.isEmpty ? null : normalized;
  }
}
