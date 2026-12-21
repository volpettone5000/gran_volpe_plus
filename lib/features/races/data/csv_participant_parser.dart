import 'package:csv/csv.dart';

class CsvParticipantRecord {
  const CsvParticipantRecord({
    required this.rowNumber,
    required this.firstName,
    required this.lastName,
    required this.bibNumber,
    required this.errors,
  });

  final int rowNumber;
  final String firstName;
  final String lastName;
  final String bibNumber;
  final List<String> errors;
}

class CsvParticipantDocument {
  const CsvParticipantDocument({required this.records, this.error});

  final List<CsvParticipantRecord> records;
  final String? error;
}

class CsvParticipantParser {
  const CsvParticipantParser();

  CsvParticipantDocument parse(String contents) {
    final normalizedContents = contents.startsWith('\uFEFF')
        ? contents.substring(1)
        : contents;
    if (normalizedContents.trim().isEmpty) {
      return const CsvParticipantDocument(
        records: [],
        error: 'Il file CSV è vuoto.',
      );
    }

    final List<List<dynamic>> rows;
    try {
      rows = csv.decode(normalizedContents);
    } on FormatException catch (exception) {
      return CsvParticipantDocument(
        records: const [],
        error: 'Formato CSV non valido: ${exception.message}',
      );
    }
    if (rows.isEmpty) {
      return const CsvParticipantDocument(
        records: [],
        error: 'Il file CSV non contiene righe.',
      );
    }

    final headers = rows.first
        .map((value) => value.toString().trim().toLowerCase())
        .toList(growable: false);
    const requiredHeaders = ['nome', 'cognome', 'pettorale'];
    if (headers.length != requiredHeaders.length ||
        headers.toSet().length != headers.length ||
        !requiredHeaders.every(headers.contains)) {
      return const CsvParticipantDocument(
        records: [],
        error: 'Le colonne devono essere: Nome, Cognome, Pettorale.',
      );
    }

    final nameIndex = headers.indexOf('nome');
    final surnameIndex = headers.indexOf('cognome');
    final bibIndex = headers.indexOf('pettorale');
    final records = <CsvParticipantRecord>[];
    for (var index = 1; index < rows.length; index++) {
      final row = rows[index];
      if (row.every((value) => value.toString().trim().isEmpty)) {
        continue;
      }
      final errors = <String>[];
      if (row.length != headers.length) {
        errors.add('La riga deve contenere esattamente 3 colonne.');
      }
      String valueAt(int column) =>
          column < row.length ? row[column].toString().trim() : '';

      records.add(
        CsvParticipantRecord(
          rowNumber: index + 1,
          firstName: valueAt(nameIndex),
          lastName: valueAt(surnameIndex),
          bibNumber: valueAt(bibIndex),
          errors: errors,
        ),
      );
    }
    if (records.isEmpty) {
      return const CsvParticipantDocument(
        records: [],
        error: 'Il file CSV non contiene atleti da importare.',
      );
    }
    return CsvParticipantDocument(records: records);
  }
}
