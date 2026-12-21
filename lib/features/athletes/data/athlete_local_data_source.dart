import 'package:sqflite/sqflite.dart';

import '../domain/athlete.dart';

class AthleteLocalDataSource {
  const AthleteLocalDataSource(this._database);

  final Database _database;

  Future<List<Athlete>> searchAthletes(
    String query, {
    bool includeArchived = false,
  }) async {
    final normalizedQuery = query.trim().toLowerCase();
    final clauses = <String>[];
    final arguments = <Object?>[];
    if (!includeArchived) {
      clauses.add('archived_at IS NULL');
    }
    if (normalizedQuery.isNotEmpty) {
      clauses.add(
        '(LOWER(first_name) LIKE ? OR LOWER(last_name) LIKE ? '
        "OR LOWER(first_name || ' ' || last_name) LIKE ?)",
      );
      final pattern = '%$normalizedQuery%';
      arguments.addAll([pattern, pattern, pattern]);
    }

    final rows = await _database.query(
      'athletes',
      where: clauses.isEmpty ? null : clauses.join(' AND '),
      whereArgs: arguments.isEmpty ? null : arguments,
      orderBy: 'last_name COLLATE NOCASE, first_name COLLATE NOCASE',
    );
    return rows.map(_fromRow).toList(growable: false);
  }

  Future<List<Athlete>> findByName(
    String firstName,
    String lastName, {
    bool includeArchived = false,
  }) async {
    final rows = await _database.query(
      'athletes',
      where:
          'LOWER(TRIM(first_name)) = ? AND LOWER(TRIM(last_name)) = ?'
          '${includeArchived ? '' : ' AND archived_at IS NULL'}',
      whereArgs: [
        firstName.trim().toLowerCase(),
        lastName.trim().toLowerCase(),
      ],
      orderBy: 'id',
    );
    return rows.map(_fromRow).toList(growable: false);
  }

  Future<Athlete> createAthlete({
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  }) async {
    final createdAt = DateTime.now().toUtc();
    final id = await _database.insert('athletes', {
      'first_name': firstName.trim(),
      'last_name': lastName.trim(),
      'created_at': createdAt.toIso8601String(),
      'birth_year': birthYear,
      'team': _normalizeTeam(team),
    });
    return Athlete(
      id: id,
      firstName: firstName.trim(),
      lastName: lastName.trim(),
      createdAt: createdAt,
      archivedAt: null,
      birthYear: birthYear,
      team: _normalizeTeam(team),
    );
  }

  Future<Athlete> updateAthlete({
    required int id,
    required String firstName,
    required String lastName,
    int? birthYear,
    String? team,
  }) async {
    final changed = await _database.update(
      'athletes',
      {
        'first_name': firstName.trim(),
        'last_name': lastName.trim(),
        'birth_year': birthYear,
        'team': _normalizeTeam(team),
      },
      where: 'id = ?',
      whereArgs: [id],
    );
    if (changed == 0) {
      throw StateError('Atleta $id non trovato.');
    }

    final rows = await _database.query(
      'athletes',
      where: 'id = ?',
      whereArgs: [id],
      limit: 1,
    );
    return _fromRow(rows.single);
  }

  Future<void> archiveAthlete(int id) async {
    final changed = await _database.update(
      'athletes',
      {'archived_at': DateTime.now().toUtc().toIso8601String()},
      where: 'id = ? AND archived_at IS NULL',
      whereArgs: [id],
    );
    if (changed == 0) {
      throw StateError('Atleta $id non trovato o già archiviato.');
    }
  }

  Future<void> restoreAthlete(int id) async {
    final changed = await _database.update(
      'athletes',
      {'archived_at': null},
      where: 'id = ? AND archived_at IS NOT NULL',
      whereArgs: [id],
    );
    if (changed == 0) {
      throw StateError('Atleta $id non trovato o già attivo.');
    }
  }

  Athlete _fromRow(Map<String, Object?> row) {
    return Athlete(
      id: row['id']! as int,
      firstName: row['first_name']! as String,
      lastName: row['last_name']! as String,
      createdAt: DateTime.parse(row['created_at']! as String),
      archivedAt: row['archived_at'] == null
          ? null
          : DateTime.parse(row['archived_at']! as String),
      birthYear: row['birth_year'] as int?,
      team: row['team'] as String?,
    );
  }

  String? _normalizeTeam(String? team) {
    final normalizedTeam = team?.trim();
    return normalizedTeam == null || normalizedTeam.isEmpty
        ? null
        : normalizedTeam;
  }
}
