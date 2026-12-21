import 'package:flutter/foundation.dart';

import '../../athletes/domain/athlete.dart';
import '../../athletes/domain/athlete_repository.dart';
import '../data/csv_participant_parser.dart';
import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';

class CsvImportPreviewRow {
  CsvImportPreviewRow(CsvParticipantRecord record)
    : rowNumber = record.rowNumber,
      firstName = record.firstName,
      lastName = record.lastName,
      bibNumber = record.bibNumber,
      errors = List.of(record.errors);

  final int rowNumber;
  String firstName;
  String lastName;
  String bibNumber;
  List<String> errors;
  List<Athlete> matchingAthletes = const [];
  int? selectedAthleteId;
  bool createNewProfile = false;
  bool restoreArchivedProfile = false;
}

class CsvParticipantImportController extends ChangeNotifier {
  CsvParticipantImportController(
    this._athleteRepository,
    this._participationRepository,
    this._parser, {
    required this.raceId,
  });

  final AthleteRepository _athleteRepository;
  final RaceParticipationRepository _participationRepository;
  final CsvParticipantParser _parser;
  final int raceId;

  List<CsvImportPreviewRow> rows = [];
  String? fileError;
  String? importError;
  bool isLoading = false;
  bool isImporting = false;
  List<RaceParticipant> _existingParticipants = const [];

  bool get canConfirm =>
      !isLoading &&
      !isImporting &&
      rows.isNotEmpty &&
      fileError == null &&
      importError == null &&
      rows.every((row) => row.errors.isEmpty);

  Future<void> loadCsv(String contents) async {
    isLoading = true;
    fileError = null;
    importError = null;
    rows = [];
    notifyListeners();
    try {
      final document = _parser.parse(contents);
      fileError = document.error;
      if (fileError != null) {
        return;
      }

      _existingParticipants = await _participationRepository.getParticipants(
        raceId,
      );
      rows = document.records.map(CsvImportPreviewRow.new).toList();
      for (final row in rows) {
        if (row.firstName.isEmpty || row.lastName.isEmpty) {
          continue;
        }
        row.matchingAthletes = await _athleteRepository.findByName(
          row.firstName,
          row.lastName,
          includeArchived: true,
        );
        if (row.matchingAthletes.length == 1) {
          row.selectedAthleteId = row.matchingAthletes.single.id;
        }
      }
      _validateRows();
    } catch (exception) {
      fileError = 'Impossibile leggere il file CSV: $exception';
    } finally {
      isLoading = false;
      notifyListeners();
    }
  }

  Future<void> updateFirstName(int rowNumber, String value) async {
    final row = _row(rowNumber);
    row.firstName = value;
    await _resolveEditedName(row);
  }

  Future<void> updateLastName(int rowNumber, String value) async {
    final row = _row(rowNumber);
    row.lastName = value;
    await _resolveEditedName(row);
  }

  void updateBibNumber(int rowNumber, String value) {
    _row(rowNumber).bibNumber = value;
    _revalidate();
  }

  void selectAthlete(int rowNumber, int? athleteId) {
    final row = _row(rowNumber);
    row.selectedAthleteId = athleteId;
    row.createNewProfile = false;
    row.restoreArchivedProfile = false;
    _revalidate();
  }

  void createNewProfile(int rowNumber) {
    final row = _row(rowNumber);
    row.selectedAthleteId = null;
    row.createNewProfile = true;
    row.restoreArchivedProfile = false;
    _revalidate();
  }

  void setRestoreArchivedProfile(int rowNumber, bool value) {
    _row(rowNumber).restoreArchivedProfile = value;
    _revalidate();
  }

  Future<bool> confirmImport() async {
    if (!canConfirm) {
      return false;
    }
    isImporting = true;
    importError = null;
    notifyListeners();
    try {
      final entries = rows
          .map((row) {
            final selected = row.selectedAthleteId == null
                ? null
                : row.matchingAthletes.firstWhere(
                    (athlete) => athlete.id == row.selectedAthleteId,
                  );
            return RaceRegistrationDraft(
              firstName: row.firstName.trim(),
              lastName: row.lastName.trim(),
              bibNumber: row.bibNumber.trim(),
              athleteId: selected?.id,
              restoreArchivedAthlete: row.restoreArchivedProfile,
            );
          })
          .toList(growable: false);
      await _participationRepository.importParticipants(
        raceId: raceId,
        entries: entries,
      );
      return true;
    } catch (exception) {
      importError = 'Importazione non completata: $exception';
      return false;
    } finally {
      isImporting = false;
      notifyListeners();
    }
  }

  CsvImportPreviewRow _row(int rowNumber) {
    return rows.singleWhere((row) => row.rowNumber == rowNumber);
  }

  Future<void> _resolveEditedName(CsvImportPreviewRow row) async {
    row.matchingAthletes = const [];
    row.selectedAthleteId = null;
    row.createNewProfile = false;
    row.restoreArchivedProfile = false;
    if (row.firstName.trim().isEmpty || row.lastName.trim().isEmpty) {
      _revalidate();
      return;
    }
    try {
      row.matchingAthletes = await _athleteRepository.findByName(
        row.firstName,
        row.lastName,
        includeArchived: true,
      );
    } catch (exception) {
      importError = 'Ricerca anagrafica non riuscita: $exception';
      _validateRows();
      notifyListeners();
      return;
    }
    if (row.matchingAthletes.length == 1) {
      row.selectedAthleteId = row.matchingAthletes.single.id;
    }
    _revalidate();
  }

  void _revalidate() {
    importError = null;
    _validateRows();
    notifyListeners();
  }

  void _validateRows() {
    final occupiedBibNumbers = _existingParticipants
        .map((participant) => _normalize(participant.participation.bibNumber))
        .toSet();
    final registeredAthleteIds = _existingParticipants
        .map((participant) => participant.athlete.id)
        .toSet();
    final bibRows = <String, List<CsvImportPreviewRow>>{};
    final nameRows = <String, List<CsvImportPreviewRow>>{};

    for (final row in rows) {
      row.errors = row.errors
          .where((error) => error.startsWith('La riga deve contenere'))
          .toList();
      if (row.firstName.trim().isEmpty) {
        row.errors.add('Inserisci il nome.');
      }
      if (row.lastName.trim().isEmpty) {
        row.errors.add('Inserisci il cognome.');
      }
      if (row.bibNumber.trim().isEmpty) {
        row.errors.add('Inserisci il pettorale.');
      }
      if (_isArchived(row) && !row.restoreArchivedProfile) {
        row.errors.add('Conferma il ripristino dell’anagrafica archiviata.');
      }
      if (row.matchingAthletes.length > 1 &&
          row.selectedAthleteId == null &&
          !row.createNewProfile) {
        row.errors.add('Seleziona l’atleta esistente o crea un nuovo profilo.');
      }
      if (row.matchingAthletes.isEmpty &&
          row.selectedAthleteId == null &&
          !row.createNewProfile) {
        row.errors.add('Scegli se creare un nuovo profilo atleta.');
      }
      final selectedAthleteId = row.selectedAthleteId;
      if (selectedAthleteId != null &&
          registeredAthleteIds.contains(selectedAthleteId)) {
        row.errors.add('L’atleta è già iscritto a questa gara.');
      }
      final bibKey = _normalize(row.bibNumber);
      if (bibKey.isNotEmpty) {
        if (occupiedBibNumbers.contains(bibKey)) {
          row.errors.add('Pettorale già assegnato in questa gara.');
        }
        bibRows.putIfAbsent(bibKey, () => []).add(row);
      }
      final nameKey =
          '${_normalize(row.firstName)}|${_normalize(row.lastName)}';
      if (nameKey != '|') {
        nameRows.putIfAbsent(nameKey, () => []).add(row);
      }
    }

    for (final duplicates in bibRows.values.where(
      (items) => items.length > 1,
    )) {
      for (final row in duplicates) {
        row.errors.add('Pettorale duplicato nel file.');
      }
    }
    for (final duplicates in nameRows.values.where(
      (items) => items.length > 1,
    )) {
      final selectedIds = duplicates
          .map((row) => row.selectedAthleteId)
          .toList();
      final distinctExistingAthletes =
          selectedIds.every((id) => id != null) &&
          selectedIds.toSet().length == selectedIds.length;
      final explicitlyCreatedProfiles = duplicates.every(
        (row) => row.selectedAthleteId == null && row.createNewProfile,
      );
      if (!distinctExistingAthletes && !explicitlyCreatedProfiles) {
        for (final row in duplicates) {
          row.errors.add('Nominativo duplicato nel file: verifica gli atleti.');
        }
      }
    }
  }

  bool _isArchived(CsvImportPreviewRow row) {
    final athleteId = row.selectedAthleteId;
    if (athleteId == null) {
      return false;
    }
    return row.matchingAthletes
        .firstWhere((athlete) => athlete.id == athleteId)
        .isArchived;
  }

  String _normalize(String value) => value.trim().toLowerCase();
}
