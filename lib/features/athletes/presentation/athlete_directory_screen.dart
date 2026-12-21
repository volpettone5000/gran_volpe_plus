import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../../../theme/app_theme.dart';
import '../application/athlete_directory_controller.dart';
import '../application/athlete_editor_controller.dart';
import '../domain/athlete.dart';
import '../domain/athlete_repository.dart';

class AthleteDirectoryScreen extends StatefulWidget {
  const AthleteDirectoryScreen({super.key, required this.repository});

  final AthleteRepository repository;

  @override
  State<AthleteDirectoryScreen> createState() => _AthleteDirectoryScreenState();
}

class _AthleteDirectoryScreenState extends State<AthleteDirectoryScreen> {
  late final AthleteDirectoryController _controller;

  @override
  void initState() {
    super.initState();
    _controller = AthleteDirectoryController(widget.repository)..load();
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _editAthlete([Athlete? athlete]) async {
    final saved = await Navigator.of(context).push<bool>(
      MaterialPageRoute<bool>(
        builder: (_) => AthleteEditorScreen(
          repository: widget.repository,
          athlete: athlete,
        ),
      ),
    );
    if (saved == true) {
      await _controller.load();
    }
  }

  Future<void> _archive(Athlete athlete) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Archivia atleta'),
        content: Text(
          'Archiviare ${athlete.fullName}? Lo storico delle iscrizioni resterà disponibile.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Annulla'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('Archivia'),
          ),
        ],
      ),
    );
    if (confirmed != true) {
      return;
    }
    try {
      await _controller.archive(athlete.id);
    } catch (error) {
      _showError('Archiviazione non riuscita: $error');
    }
  }

  Future<void> _restore(Athlete athlete) async {
    try {
      await _controller.restore(athlete.id);
    } catch (error) {
      _showError('Ripristino non riuscito: $error');
    }
  }

  void _showError(String message) {
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(message)));
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Gestione atleti'),
        actions: [
          IconButton(
            tooltip: 'Aggiungi atleta',
            onPressed: _editAthlete,
            icon: const Icon(Icons.person_add_alt_1_rounded),
          ),
        ],
      ),
      body: AnimatedBuilder(
        animation: _controller,
        builder: (context, _) {
          return Column(
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(20, 12, 20, 4),
                child: TextField(
                  decoration: const InputDecoration(
                    labelText: 'Cerca atleta',
                    hintText: 'Nome o cognome',
                    prefixIcon: Icon(Icons.search_rounded),
                    border: OutlineInputBorder(),
                  ),
                  onChanged: _controller.search,
                ),
              ),
              SwitchListTile(
                contentPadding: const EdgeInsets.symmetric(horizontal: 20),
                title: const Text('Mostra anche gli atleti archiviati'),
                value: _controller.showArchived,
                onChanged: _controller.setShowArchived,
              ),
              Expanded(child: _buildResults()),
            ],
          );
        },
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: _editAthlete,
        icon: const Icon(Icons.person_add_alt_1_rounded),
        label: const Text('Nuovo atleta'),
      ),
    );
  }

  Widget _buildResults() {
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
    if (_controller.athletes.isEmpty) {
      return const Center(child: Text('Nessun atleta trovato.'));
    }
    return ListView.separated(
      padding: const EdgeInsets.fromLTRB(20, 4, 20, 96),
      itemCount: _controller.athletes.length,
      separatorBuilder: (_, _) => const SizedBox(height: 8),
      itemBuilder: (context, index) {
        final athlete = _controller.athletes[index];
        return _AthleteTile(
          athlete: athlete,
          onEdit: () => _editAthlete(athlete),
          onArchive: () => _archive(athlete),
          onRestore: () => _restore(athlete),
        );
      },
    );
  }
}

class _AthleteTile extends StatelessWidget {
  const _AthleteTile({
    required this.athlete,
    required this.onEdit,
    required this.onArchive,
    required this.onRestore,
  });

  final Athlete athlete;
  final VoidCallback onEdit;
  final VoidCallback onArchive;
  final VoidCallback onRestore;

  @override
  Widget build(BuildContext context) {
    final details = <String>[
      if (athlete.birthYear case final birthYear?) 'Nato nel $birthYear',
      if (athlete.team case final team? when team.trim().isNotEmpty)
        team.trim(),
      if (athlete.isArchived) 'Archiviato',
    ];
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
          child: Text(athlete.firstName.characters.first.toUpperCase()),
        ),
        title: Text(athlete.fullName),
        subtitle: details.isEmpty ? null : Text(details.join('\n')),
        trailing: PopupMenuButton<String>(
          tooltip: 'Azioni atleta',
          onSelected: (action) {
            if (action == 'edit') {
              onEdit();
            } else if (action == 'archive') {
              onArchive();
            } else {
              onRestore();
            }
          },
          itemBuilder: (context) => [
            if (!athlete.isArchived)
              const PopupMenuItem(value: 'edit', child: Text('Modifica')),
            PopupMenuItem(
              value: athlete.isArchived ? 'restore' : 'archive',
              child: Text(athlete.isArchived ? 'Ripristina' : 'Archivia'),
            ),
          ],
        ),
      ),
    );
  }
}

class AthleteEditorScreen extends StatefulWidget {
  const AthleteEditorScreen({
    super.key,
    required this.repository,
    this.athlete,
  });

  final AthleteRepository repository;
  final Athlete? athlete;

  @override
  State<AthleteEditorScreen> createState() => _AthleteEditorScreenState();
}

class _AthleteEditorScreenState extends State<AthleteEditorScreen> {
  late final AthleteEditorController _controller;
  final _formKey = GlobalKey<FormState>();

  @override
  void initState() {
    super.initState();
    _controller = AthleteEditorController(
      widget.repository,
      athlete: widget.athlete,
    );
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _save() async {
    if (!_formKey.currentState!.validate()) {
      return;
    }
    final saved = await _controller.save();
    if (saved != null && mounted) {
      Navigator.of(context).pop(true);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: Text(
          widget.athlete == null ? 'Nuovo atleta' : 'Modifica atleta',
        ),
      ),
      body: AnimatedBuilder(
        animation: _controller,
        builder: (context, _) => Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 560),
            child: Form(
              key: _formKey,
              child: ListView(
                padding: const EdgeInsets.all(24),
                shrinkWrap: true,
                children: [
                  TextFormField(
                    initialValue: _controller.firstName,
                    decoration: const InputDecoration(
                      labelText: 'Nome *',
                      border: OutlineInputBorder(),
                    ),
                    textCapitalization: TextCapitalization.words,
                    onChanged: (value) => _controller.firstName = value,
                    validator: (value) => value == null || value.trim().isEmpty
                        ? 'Inserisci il nome.'
                        : null,
                  ),
                  const SizedBox(height: 16),
                  TextFormField(
                    initialValue: _controller.lastName,
                    decoration: const InputDecoration(
                      labelText: 'Cognome *',
                      border: OutlineInputBorder(),
                    ),
                    textCapitalization: TextCapitalization.words,
                    onChanged: (value) => _controller.lastName = value,
                    validator: (value) => value == null || value.trim().isEmpty
                        ? 'Inserisci il cognome.'
                        : null,
                  ),
                  const SizedBox(height: 16),
                  TextFormField(
                    initialValue: _controller.birthYear,
                    decoration: const InputDecoration(
                      labelText: 'Anno di nascita',
                      border: OutlineInputBorder(),
                    ),
                    keyboardType: TextInputType.number,
                    inputFormatters: [
                      FilteringTextInputFormatter.digitsOnly,
                      LengthLimitingTextInputFormatter(4),
                    ],
                    onChanged: (value) => _controller.birthYear = value,
                    validator: (_) => _controller.birthYearValidationError,
                  ),
                  const SizedBox(height: 16),
                  TextFormField(
                    initialValue: _controller.team,
                    decoration: const InputDecoration(
                      labelText: 'Squadra / società sportiva',
                      border: OutlineInputBorder(),
                    ),
                    textCapitalization: TextCapitalization.words,
                    onChanged: (value) => _controller.team = value,
                  ),
                  if (_controller.error case final error?) ...[
                    const SizedBox(height: 12),
                    Text(
                      error,
                      style: TextStyle(
                        color: Theme.of(context).colorScheme.error,
                      ),
                    ),
                  ],
                  const SizedBox(height: 24),
                  FilledButton(
                    onPressed: _controller.isSaving ? null : _save,
                    child: Text(
                      _controller.isSaving ? 'Salvataggio...' : 'Salva atleta',
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
