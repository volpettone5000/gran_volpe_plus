import 'package:sqflite/sqflite.dart';

import '../../athletes/domain/athlete.dart';
import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';

class DuplicateBibNumberException implements Exception {
  const DuplicateBibNumberException(this.bibNumber);

  final String bibNumber;

  @override
  String toString() =>
      'Il pettorale $bibNumber è già assegnato in questa gara.';
}

class RaceParticipationLocalDataSource {
  const RaceParticipationLocalDataSource(this._database);

  final Database _database;

  Future<List<RaceParticipant>> getParticipants(
    int raceId, {
    bool includeWithdrawn = false,
  }) async {
    final statusClause = includeWithdrawn ? '' : "AND p.status = 'registered'";
    final rows = await _database.rawQuery(
      '''
      SELECT
        p.id AS participation_id,
        p.race_id,
        p.athlete_id,
        p.bib_number,
        p.status AS participation_status,
        p.assigned_at,
        a.first_name,
        a.last_name,
        a.created_at AS athlete_created_at,
        a.archived_at AS athlete_archived_at,
        a.birth_year,
        a.team
      FROM race_athletes p
      JOIN athletes a ON a.id = p.athlete_id
      WHERE p.race_id = ? $statusClause
      ORDER BY p.bib_number COLLATE NOCASE, a.last_name COLLATE NOCASE
      ''',
      [raceId],
    );
    return rows.map(_fromRow).toList(growable: false);
  }

  Future<RaceParticipation> registerAthlete({
    required int raceId,
    required int athleteId,
    required String bibNumber,
  }) {
    return _database
        .transaction((transaction) async {
          final id = await _registerAthleteInTransaction(
            transaction,
            raceId: raceId,
            athleteId: athleteId,
            bibNumber: bibNumber,
          );
          return _getParticipation(transaction, id);
        })
        .onError<DatabaseException>((error, stackTrace) {
          _rethrowRegistrationError(error, stackTrace, bibNumber);
        });
  }

  Future<int> _registerAthleteInTransaction(
    Transaction transaction, {
    required int raceId,
    required int athleteId,
    required String bibNumber,
  }) async {
    final normalizedBib = bibNumber.trim();
    if (normalizedBib.isEmpty) {
      throw ArgumentError.value(
        bibNumber,
        'bibNumber',
        'Non può essere vuoto.',
      );
    }

    final athleteRows = await transaction.query(
      'athletes',
      columns: ['archived_at'],
      where: 'id = ?',
      whereArgs: [athleteId],
      limit: 1,
    );
    if (athleteRows.isEmpty) {
      throw StateError('Atleta $athleteId non trovato.');
    }
    if (athleteRows.single['archived_at'] != null) {
      throw StateError('Ripristina l’anagrafica prima di iscrivere l’atleta.');
    }

    final existing = await transaction.query(
      'race_athletes',
      where: 'race_id = ? AND athlete_id = ?',
      whereArgs: [raceId, athleteId],
      limit: 1,
    );
    final now = DateTime.now().toUtc().toIso8601String();
    if (existing.isEmpty) {
      return transaction.insert('race_athletes', {
        'race_id': raceId,
        'athlete_id': athleteId,
        'bib_number': normalizedBib,
        'assigned_at': now,
        'status': ParticipationStatus.registered.name,
      });
    }
    return _restoreExisting(transaction, existing.single, normalizedBib, now);
  }

  Future<int> _restoreExisting(
    Transaction transaction,
    Map<String, Object?> existing,
    String bibNumber,
    String now,
  ) async {
    if (existing['status'] == ParticipationStatus.registered.name) {
      throw StateError('L’atleta è già iscritto a questa gara.');
    }
    await transaction.update(
      'race_athletes',
      {
        'bib_number': bibNumber,
        'assigned_at': now,
        'status': ParticipationStatus.registered.name,
      },
      where: 'id = ?',
      whereArgs: [existing['id']],
    );
    return existing['id']! as int;
  }

  Future<RaceParticipant> registerNewAthlete({
    required int raceId,
    required String firstName,
    required String lastName,
    required String bibNumber,
  }) {
    return _database
        .transaction((transaction) async {
          final createdAt = DateTime.now().toUtc().toIso8601String();
          final athleteId = await transaction.insert('athletes', {
            'first_name': firstName.trim(),
            'last_name': lastName.trim(),
            'created_at': createdAt,
          });
          final participationId = await _registerAthleteInTransaction(
            transaction,
            raceId: raceId,
            athleteId: athleteId,
            bibNumber: bibNumber,
          );
          return _getParticipant(transaction, participationId);
        })
        .onError<DatabaseException>((error, stackTrace) {
          _rethrowRegistrationError(error, stackTrace, bibNumber);
        });
  }

  Future<void> importParticipants({
    required int raceId,
    required List<RaceRegistrationDraft> entries,
  }) {
    return _database
        .transaction((transaction) async {
          for (final entry in entries) {
            final athleteId = entry.athleteId == null
                ? await transaction.insert('athletes', {
                    'first_name': entry.firstName.trim(),
                    'last_name': entry.lastName.trim(),
                    'created_at': DateTime.now().toUtc().toIso8601String(),
                  })
                : entry.athleteId!;

            if (entry.restoreArchivedAthlete) {
              await transaction.update(
                'athletes',
                {'archived_at': null},
                where: 'id = ? AND archived_at IS NOT NULL',
                whereArgs: [athleteId],
              );
            }

            await _registerAthleteInTransaction(
              transaction,
              raceId: raceId,
              athleteId: athleteId,
              bibNumber: entry.bibNumber,
            );
          }
        })
        .onError<DatabaseException>((error, stackTrace) {
          _rethrowRegistrationError(
            error,
            stackTrace,
            entries.isEmpty ? '' : entries.first.bibNumber,
          );
        });
  }

  Never _rethrowRegistrationError(
    DatabaseException error,
    StackTrace stackTrace,
    String bibNumber,
  ) {
    if (error.isUniqueConstraintError()) {
      throw DuplicateBibNumberException(bibNumber.trim());
    }
    Error.throwWithStackTrace(error, stackTrace);
  }

  Future<RaceParticipation> updateBibNumber({
    required int participationId,
    required String bibNumber,
  }) {
    return _database
        .transaction((transaction) async {
          final current = await transaction.query(
            'race_athletes',
            where: 'id = ? AND status = ?',
            whereArgs: [participationId, ParticipationStatus.registered.name],
            limit: 1,
          );
          if (current.isEmpty) {
            throw StateError(
              'Iscrizione $participationId non trovata o ritirata.',
            );
          }
          if (bibNumber.trim().isEmpty) {
            throw ArgumentError.value(
              bibNumber,
              'bibNumber',
              'Non può essere vuoto.',
            );
          }
          await transaction.update(
            'race_athletes',
            {'bib_number': bibNumber.trim()},
            where: 'id = ?',
            whereArgs: [participationId],
          );
          return _getParticipation(transaction, participationId);
        })
        .onError<DatabaseException>((error, stackTrace) {
          _rethrowRegistrationError(error, stackTrace, bibNumber);
        });
  }

  Future<void> withdrawParticipation(int participationId) async {
    final changed = await _database.update(
      'race_athletes',
      {'status': ParticipationStatus.withdrawn.name},
      where: 'id = ? AND status = ?',
      whereArgs: [participationId, ParticipationStatus.registered.name],
    );
    if (changed == 0) {
      throw StateError(
        'Iscrizione $participationId non trovata o già ritirata.',
      );
    }
  }

  Future<int> countActiveParticipants(int raceId) async {
    final result = await _database.rawQuery(
      "SELECT COUNT(*) AS count FROM race_athletes "
      "WHERE race_id = ? AND status = 'registered'",
      [raceId],
    );
    return Sqflite.firstIntValue(result) ?? 0;
  }

  Future<int> countPassages(int raceId) async {
    final result = await _database.rawQuery(
      'SELECT COUNT(*) AS count FROM race_passages p '
      'JOIN race_athletes r ON r.id = p.race_athlete_id '
      'WHERE r.race_id = ?',
      [raceId],
    );
    return Sqflite.firstIntValue(result) ?? 0;
  }

  Future<RaceParticipation> _getParticipation(
    DatabaseExecutor database,
    int id,
  ) async {
    final rows = await database.query(
      'race_athletes',
      where: 'id = ?',
      whereArgs: [id],
      limit: 1,
    );
    if (rows.isEmpty) {
      throw StateError('Iscrizione $id non trovata.');
    }
    final row = rows.single;
    return RaceParticipation(
      id: row['id']! as int,
      raceId: row['race_id']! as int,
      athleteId: row['athlete_id']! as int,
      bibNumber: row['bib_number']! as String,
      status: ParticipationStatus.values.byName(row['status']! as String),
      assignedAt: DateTime.parse(row['assigned_at']! as String),
    );
  }

  Future<RaceParticipant> _getParticipant(
    DatabaseExecutor database,
    int participationId,
  ) async {
    final rows = await database.rawQuery(
      '''
      SELECT
        p.id AS participation_id,
        p.race_id,
        p.athlete_id,
        p.bib_number,
        p.status AS participation_status,
        p.assigned_at,
        a.first_name,
        a.last_name,
        a.created_at AS athlete_created_at,
        a.archived_at AS athlete_archived_at,
        a.birth_year,
        a.team
      FROM race_athletes p
      JOIN athletes a ON a.id = p.athlete_id
      WHERE p.id = ?
      ''',
      [participationId],
    );
    if (rows.isEmpty) {
      throw StateError('Iscrizione $participationId non trovata.');
    }
    return _fromRow(rows.single);
  }

  RaceParticipant _fromRow(Map<String, Object?> row) {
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
    return RaceParticipant(
      athlete: athlete,
      participation: RaceParticipation(
        id: row['participation_id']! as int,
        raceId: row['race_id']! as int,
        athleteId: row['athlete_id']! as int,
        bibNumber: row['bib_number']! as String,
        status: ParticipationStatus.values.byName(
          row['participation_status']! as String,
        ),
        assignedAt: DateTime.parse(row['assigned_at']! as String),
      ),
    );
  }
}
