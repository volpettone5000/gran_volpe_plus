import 'dart:convert';

import 'package:file_picker/file_picker.dart';
import 'package:material_ui/material_ui.dart';

import '../../../theme/app_theme.dart';
import '../../athletes/domain/athlete.dart';
import '../../athletes/domain/athlete_repository.dart';
import '../application/csv_participant_import_controller.dart';
import '../application/race_participants_controller.dart';
import '../data/csv_participant_parser.dart';
import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';

class RaceParticipantsScreen extends StatefulWidget {
  const RaceParticipantsScreen({
    super.key,
    required this.raceId,
    required this.raceName,
    required this.athleteRepository,
    required this.participationRepository,
  });

  final int raceId;
  final String raceName;
  final AthleteRepository athleteRepository;
  final RaceParticipationRepository participationRepository;

  @override
  State<RaceParticipantsScreen> createState() => _RaceParticipantsScreenState();
}

class _RaceParticipantsScreenState extends State<RaceParticipantsScreen> {
  late final RaceParticipantsController _controller;

  @override
  void initState() {
    super.initState();
    _controller = RaceParticipantsController(
      widget.athleteRepository,
      widget.participationRepository,
      widget.raceId,
    )..load();
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _addParticipant() async {
    await _controller.searchAthletes('');
    if (!mounted) {
      return;
    }
    final draft = await showDialog<_ParticipantDraft>(
      context: context,
      builder: (_) => _AddParticipantDialog(controller: _controller),
    );
    if (draft == null) {
      return;
    }
    try {
      if (draft.athleteId != null) {
        await _controller.registerAthlete(
          athleteId: draft.athleteId!,
          bibNumber: draft.bibNumber,
        );
      } else {
        await _controller.registerNewAthlete(
          firstName: draft.firstName!,
          lastName: draft.lastName!,
          bibNumber: draft.bibNumber,
        );
      }
    } catch (error) {
      _showError('Iscrizione non riuscita: $error');
    }
  }

  Future<void> _editBib(RaceParticipant participant) async {
    final bib = await showDialog<String>(
      context: context,
      builder: (_) => _BibNumberDialog(
        title: 'Modifica pettorale',
        initialValue: participant.participation.bibNumber,
      ),
    );
    if (bib == null) {
      return;
    }
    try {
      await _controller.updateBib(
        participationId: participant.participation.id,
        bibNumber: bib,
      );
    } catch (error) {
      _showError('Modifica pettorale non riuscita: $error');
    }
  }

  Future<void> _withdraw(RaceParticipant participant) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Ritira iscrizione'),
        content: Text(
          'Ritirare ${participant.athlete.fullName}? '
          'I passaggi storici saranno conservati e il pettorale verrà liberato.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Annulla'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('Ritira'),
          ),
        ],
      ),
    );
    if (confirmed != true) {
      return;
    }
    try {
      await _controller.withdraw(participant.participation.id);
    } catch (error) {
      _showError('Ritiro non riuscito: $error');
    }
  }

  Future<void> _importCsv() async {
    CsvParticipantImportController? importController;
    try {
      final files = await FilePicker.pickFiles(
        type: FileType.custom,
        allowedExtensions: const ['csv'],
      );
      if (files.isEmpty) {
        return;
      }
      final file = files.single;
      final currentImportController = CsvParticipantImportController(
        widget.athleteRepository,
        widget.participationRepository,
        const CsvParticipantParser(),
        raceId: widget.raceId,
      );
      importController = currentImportController;
      final bytes = await file.readAsBytes();
      await currentImportController.loadCsv(
        utf8.decode(bytes, allowMalformed: false),
      );
      if (!mounted) {
        return;
      }
      final imported = await showDialog<bool>(
        context: context,
        builder: (_) => CsvParticipantImportDialog(
          fileName: file.name,
          controller: currentImportController,
        ),
      );
      if (imported == true) {
        await _controller.load();
      }
    } on FormatException catch (error) {
      _showError('Il file deve essere codificato in UTF-8: $error');
    } catch (error) {
      _showError('Importazione CSV non riuscita: $error');
    } finally {
      importController?.dispose();
    }
  }

  void _showError(String message) {
    if (!mounted) {
      return;
    }
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(message)));
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: Text('Iscritti · ${widget.raceName}'),
        actions: [
          IconButton(
            tooltip: 'Importa CSV',
            onPressed: _importCsv,
            icon: const Icon(Icons.upload_file_rounded),
          ),
        ],
      ),
      body: AnimatedBuilder(
        animation: _controller,
        builder: (context, _) => Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 12, 20, 4),
              child: TextField(
                decoration: const InputDecoration(
                  labelText: 'Cerca iscritti',
                  hintText: 'Nome, cognome o pettorale',
                  prefixIcon: Icon(Icons.search_rounded),
                  border: OutlineInputBorder(),
                ),
                onChanged: _controller.searchParticipants,
              ),
            ),
            SwitchListTile(
              contentPadding: const EdgeInsets.symmetric(horizontal: 20),
              title: const Text('Mostra iscrizioni ritirate'),
              value: _controller.showWithdrawn,
              onChanged: _controller.setShowWithdrawn,
            ),
            Expanded(child: _buildParticipants()),
          ],
        ),
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: _addParticipant,
        icon: const Icon(Icons.person_add_alt_1_rounded),
        label: const Text('Aggiungi iscritto'),
      ),
    );
  }

  Widget _buildParticipants() {
    if (_controller.isLoading) {
      return const Center(child: CircularProgressIndicator());
    }
    if (_controller.error case final error?) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(error, textAlign: TextAlign.center),
              const SizedBox(height: 12),
              OutlinedButton(
                onPressed: _controller.load,
                child: const Text('Riprova'),
              ),
            ],
          ),
        ),
      );
    }
    final participants = _controller.filteredParticipants;
    if (participants.isEmpty) {
      return const Center(child: Text('Nessun iscritto trovato.'));
    }
    return ListView.separated(
      padding: const EdgeInsets.fromLTRB(20, 4, 20, 96),
      itemCount: participants.length,
      separatorBuilder: (_, _) => const SizedBox(height: 8),
      itemBuilder: (context, index) {
        final participant = participants[index];
        final withdrawn =
            participant.participation.status == ParticipationStatus.withdrawn;
        return Container(
          decoration: BoxDecoration(
            color: Colors.white,
            borderRadius: BorderRadius.circular(16),
            border: Border.all(color: const Color(0xFFE9E9E6)),
          ),
          child: ListTile(
            leading: CircleAvatar(
              backgroundColor: AppTheme.orange.withValues(alpha: 0.12),
              foregroundColor: AppTheme.orange,
              child: Text(participant.participation.bibNumber),
            ),
            title: Text(participant.athlete.fullName),
            subtitle: Text(withdrawn ? 'Ritirato' : 'Iscritto'),
            trailing: PopupMenuButton<String>(
              tooltip: 'Azioni iscrizione',
              onSelected: (action) {
                if (action == 'bib') {
                  _editBib(participant);
                } else if (action == 'withdraw') {
                  _withdraw(participant);
                } else {
                  _reRegister(participant);
                }
              },
              itemBuilder: (context) => [
                if (withdrawn)
                  const PopupMenuItem(
                    value: 'reregister',
                    child: Text('Reiscrivi'),
                  )
                else ...[
                  const PopupMenuItem(
                    value: 'bib',
                    child: Text('Modifica pettorale'),
                  ),
                  const PopupMenuItem(
                    value: 'withdraw',
                    child: Text('Ritira iscrizione'),
                  ),
                ],
              ],
            ),
          ),
        );
      },
    );
  }

  Future<void> _reRegister(RaceParticipant participant) async {
    final bibNumber = await showDialog<String>(
      context: context,
      builder: (_) => _BibNumberDialog(
        title: 'Reiscrivi atleta',
        initialValue: participant.participation.bibNumber,
      ),
    );
    if (bibNumber == null) {
      return;
    }
    try {
      await _controller.registerAthlete(
        athleteId: participant.athlete.id,
        bibNumber: bibNumber,
      );
    } catch (error) {
      _showError('Reiscrizione non riuscita: $error');
    }
  }
}

class _ParticipantDraft {
  const _ParticipantDraft.existing(this.athleteId, this.bibNumber)
    : firstName = null,
      lastName = null;

  const _ParticipantDraft.newAthlete(
    this.firstName,
    this.lastName,
    this.bibNumber,
  ) : athleteId = null;

  final int? athleteId;
  final String? firstName;
  final String? lastName;
  final String bibNumber;
}

class _AddParticipantDialog extends StatefulWidget {
  const _AddParticipantDialog({required this.controller});

  final RaceParticipantsController controller;

  @override
  State<_AddParticipantDialog> createState() => _AddParticipantDialogState();
}

class _AddParticipantDialogState extends State<_AddParticipantDialog> {
  final _bibController = TextEditingController();
  Athlete? _selectedAthlete;

  @override
  void dispose() {
    _bibController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('Aggiungi atleta esistente'),
      content: SizedBox(
        width: 480,
        child: AnimatedBuilder(
          animation: widget.controller,
          builder: (context, _) => Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              TextField(
                decoration: const InputDecoration(
                  labelText: 'Cerca per nome o cognome',
                  prefixIcon: Icon(Icons.search_rounded),
                ),
                onChanged: widget.controller.searchAthletes,
              ),
              const SizedBox(height: 8),
              Flexible(
                child: SizedBox(
                  height: 240,
                  child: widget.controller.isSearchingAthletes
                      ? const Center(child: CircularProgressIndicator())
                      : widget.controller.athleteSearchError != null
                      ? Center(
                          child: Text(
                            widget.controller.athleteSearchError!,
                            textAlign: TextAlign.center,
                          ),
                        )
                      : ListView.builder(
                          itemCount: widget.controller.availableAthletes.length,
                          itemBuilder: (context, index) {
                            final athlete =
                                widget.controller.availableAthletes[index];
                            return ListTile(
                              selected: _selectedAthlete?.id == athlete.id,
                              title: Text(athlete.fullName),
                              onTap: () => setState(() {
                                _selectedAthlete = athlete;
                              }),
                            );
                          },
                        ),
                ),
              ),
              TextField(
                controller: _bibController,
                decoration: const InputDecoration(
                  labelText: 'Numero pettorale *',
                ),
                onChanged: (_) => setState(() {}),
              ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () async {
            final draft = await showDialog<_ParticipantDraft>(
              context: context,
              builder: (_) => const _NewParticipantDialog(),
            );
            if (context.mounted && draft != null) {
              Navigator.of(context).pop(draft);
            }
          },
          child: const Text('Crea nuovo atleta'),
        ),
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Annulla'),
        ),
        FilledButton(
          onPressed:
              _selectedAthlete == null || _bibController.text.trim().isEmpty
              ? null
              : () => Navigator.of(context).pop(
                  _ParticipantDraft.existing(
                    _selectedAthlete!.id,
                    _bibController.text.trim(),
                  ),
                ),
          child: const Text('Iscrivi'),
        ),
      ],
    );
  }
}

class _NewParticipantDialog extends StatefulWidget {
  const _NewParticipantDialog();

  @override
  State<_NewParticipantDialog> createState() => _NewParticipantDialogState();
}

class _NewParticipantDialogState extends State<_NewParticipantDialog> {
  final _formKey = GlobalKey<FormState>();
  final _firstName = TextEditingController();
  final _lastName = TextEditingController();
  final _bib = TextEditingController();

  @override
  void dispose() {
    _firstName.dispose();
    _lastName.dispose();
    _bib.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('Nuovo atleta e iscrizione'),
      content: Form(
        key: _formKey,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            TextFormField(
              controller: _firstName,
              decoration: const InputDecoration(labelText: 'Nome *'),
              validator: _required,
            ),
            TextFormField(
              controller: _lastName,
              decoration: const InputDecoration(labelText: 'Cognome *'),
              validator: _required,
            ),
            TextFormField(
              controller: _bib,
              decoration: const InputDecoration(labelText: 'Pettorale *'),
              validator: _required,
            ),
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Annulla'),
        ),
        FilledButton(
          onPressed: () {
            if (!_formKey.currentState!.validate()) {
              return;
            }
            Navigator.of(context).pop(
              _ParticipantDraft.newAthlete(
                _firstName.text.trim(),
                _lastName.text.trim(),
                _bib.text.trim(),
              ),
            );
          },
          child: const Text('Crea e iscrivi'),
        ),
      ],
    );
  }

  String? _required(String? value) =>
      value == null || value.trim().isEmpty ? 'Campo obbligatorio.' : null;
}

class _BibNumberDialog extends StatefulWidget {
  const _BibNumberDialog({required this.title, required this.initialValue});

  final String title;
  final String initialValue;

  @override
  State<_BibNumberDialog> createState() => _BibNumberDialogState();
}

class _BibNumberDialogState extends State<_BibNumberDialog> {
  late final TextEditingController _controller;

  @override
  void initState() {
    super.initState();
    _controller = TextEditingController(text: widget.initialValue);
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.title),
      content: TextField(
        controller: _controller,
        autofocus: true,
        decoration: const InputDecoration(labelText: 'Numero pettorale *'),
        onChanged: (_) => setState(() {}),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Annulla'),
        ),
        FilledButton(
          onPressed: _controller.text.trim().isEmpty
              ? null
              : () => Navigator.of(context).pop(_controller.text.trim()),
          child: const Text('Conferma'),
        ),
      ],
    );
  }
}

class CsvParticipantImportDialog extends StatelessWidget {
  const CsvParticipantImportDialog({
    super.key,
    required this.fileName,
    required this.controller,
  });

  final String fileName;
  final CsvParticipantImportController controller;

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('Anteprima importazione CSV'),
      content: SizedBox(
        width: 720,
        height: MediaQuery.sizeOf(context).height * 0.62,
        child: AnimatedBuilder(
          animation: controller,
          builder: (context, _) {
            if (controller.isLoading) {
              return const Center(child: CircularProgressIndicator());
            }
            if (controller.fileError case final error?) {
              return Center(child: Text(error, textAlign: TextAlign.center));
            }
            return Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(fileName, style: Theme.of(context).textTheme.labelLarge),
                const SizedBox(height: 8),
                Text(
                  'Controlla e correggi ogni riga. L’importazione avverrà solo dopo la conferma esplicita.',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
                if (controller.importError case final error?) ...[
                  const SizedBox(height: 8),
                  Text(
                    error,
                    style: TextStyle(
                      color: Theme.of(context).colorScheme.error,
                    ),
                  ),
                ],
                const SizedBox(height: 8),
                Expanded(
                  child: ListView.separated(
                    itemCount: controller.rows.length,
                    separatorBuilder: (_, _) => const SizedBox(height: 8),
                    itemBuilder: (context, index) {
                      final row = controller.rows[index];
                      return _CsvImportRowCard(
                        row: row,
                        controller: controller,
                      );
                    },
                  ),
                ),
              ],
            );
          },
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(false),
          child: const Text('Annulla'),
        ),
        AnimatedBuilder(
          animation: controller,
          builder: (context, _) => FilledButton(
            onPressed: controller.canConfirm
                ? () async {
                    if (await controller.confirmImport() && context.mounted) {
                      Navigator.of(context).pop(true);
                    }
                  }
                : null,
            child: Text(
              controller.isImporting
                  ? 'Importazione...'
                  : 'Conferma importazione',
            ),
          ),
        ),
      ],
    );
  }
}

class _CsvImportRowCard extends StatelessWidget {
  const _CsvImportRowCard({required this.row, required this.controller});

  final CsvImportPreviewRow row;
  final CsvParticipantImportController controller;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: row.errors.isEmpty
              ? const Color(0xFFE9E9E6)
              : Theme.of(context).colorScheme.error,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('Riga ${row.rowNumber}'),
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              SizedBox(
                width: 150,
                child: TextFormField(
                  initialValue: row.firstName,
                  decoration: const InputDecoration(labelText: 'Nome'),
                  onChanged: (value) =>
                      controller.updateFirstName(row.rowNumber, value),
                ),
              ),
              SizedBox(
                width: 170,
                child: TextFormField(
                  initialValue: row.lastName,
                  decoration: const InputDecoration(labelText: 'Cognome'),
                  onChanged: (value) =>
                      controller.updateLastName(row.rowNumber, value),
                ),
              ),
              SizedBox(
                width: 120,
                child: TextFormField(
                  initialValue: row.bibNumber,
                  decoration: const InputDecoration(labelText: 'Pettorale'),
                  onChanged: (value) =>
                      controller.updateBibNumber(row.rowNumber, value),
                ),
              ),
            ],
          ),
          if (row.matchingAthletes.length > 1) ...[
            const SizedBox(height: 8),
            DropdownButtonFormField<int>(
              initialValue: row.selectedAthleteId,
              hint: const Text('Scegli atleta esistente'),
              items: row.matchingAthletes
                  .map(
                    (athlete) => DropdownMenuItem(
                      value: athlete.id,
                      child: Text(
                        '${athlete.fullName}${athlete.isArchived ? ' · archiviato' : ''}',
                      ),
                    ),
                  )
                  .toList(),
              onChanged: (id) => controller.selectAthlete(row.rowNumber, id),
            ),
            TextButton(
              onPressed: () => controller.createNewProfile(row.rowNumber),
              child: const Text('Crea un nuovo profilo'),
            ),
          ],
          if (row.selectedAthleteId != null &&
              row.matchingAthletes
                  .firstWhere((athlete) => athlete.id == row.selectedAthleteId)
                  .isArchived)
            CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Ripristina l’anagrafica archiviata'),
              value: row.restoreArchivedProfile,
              onChanged: (value) => controller.setRestoreArchivedProfile(
                row.rowNumber,
                value ?? false,
              ),
            ),
          if (row.createNewProfile)
            const Padding(
              padding: EdgeInsets.only(top: 8),
              child: Text('Nuovo profilo atleta selezionato.'),
            )
          else if (row.selectedAthleteId == null)
            TextButton(
              onPressed: () => controller.createNewProfile(row.rowNumber),
              child: const Text('Crea un nuovo profilo atleta'),
            ),
          for (final error in row.errors)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text(
                error,
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            ),
        ],
      ),
    );
  }
}
