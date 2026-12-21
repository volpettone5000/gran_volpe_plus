import 'package:material_ui/material_ui.dart';

import '../../../theme/app_theme.dart';
import '../application/race_timing_controller.dart';
import '../domain/race.dart';
import '../domain/race_passage.dart';
import '../domain/race_passage_repository.dart';
import '../domain/race_participation.dart';
import '../domain/race_participation_repository.dart';
import '../domain/race_repository.dart';
import '../domain/race_timing_calculator.dart';

class RaceTimingScreen extends StatefulWidget {
  const RaceTimingScreen({
    super.key,
    required this.race,
    required this.raceRepository,
    required this.participationRepository,
    required this.passageRepository,
  });

  final Race race;
  final RaceRepository raceRepository;
  final RaceParticipationRepository participationRepository;
  final RacePassageRepository passageRepository;

  @override
  State<RaceTimingScreen> createState() => _RaceTimingScreenState();
}

class _RaceTimingScreenState extends State<RaceTimingScreen> {
  late final RaceTimingController _controller;
  final _bibController = TextEditingController();
  final _bibFocusNode = FocusNode();

  @override
  void initState() {
    super.initState();
    _controller = RaceTimingController(
      widget.raceRepository,
      widget.participationRepository,
      widget.passageRepository,
      widget.race,
    )..load();
  }

  @override
  void dispose() {
    _controller.dispose();
    _bibController.dispose();
    _bibFocusNode.dispose();
    super.dispose();
  }

  Future<void> _recordPassage() async {
    final saved = await _controller.recordPassage(_bibController.text);
    if (saved && mounted) {
      _bibController.clear();
      _bibFocusNode.requestFocus();
    }
  }

  Future<void> _correctPassage(RacePassage passage) async {
    final current = passage.effectiveRecordedAt.toLocal();
    final date = await showDatePicker(
      context: context,
      initialDate: DateTime(current.year, current.month, current.day),
      firstDate: DateTime(2000),
      lastDate: DateTime(2100),
    );
    if (date == null || !mounted) {
      return;
    }
    final time = await showTimePicker(
      context: context,
      initialTime: TimeOfDay.fromDateTime(current),
    );
    if (time == null || !mounted) {
      return;
    }
    await _controller.correctPassage(
      passageId: passage.id,
      correctedRecordedAt: DateTime(
        date.year,
        date.month,
        date.day,
        time.hour,
        time.minute,
      ).toUtc(),
    );
  }

  Future<void> _reassignPassage(RacePassage passage) async {
    final newBibNumber = await showDialog<String>(
      context: context,
      builder: (context) => _ReassignPassageDialog(
        passage: passage,
        findRegisteredParticipant:
            _controller.findRegisteredParticipantByBibNumber,
      ),
    );
    if (newBibNumber == null || !mounted) {
      return;
    }
    await _controller.reassignPassage(
      passageId: passage.id,
      newBibNumber: newBibNumber,
    );
  }

  Future<void> _cancelPassage(RacePassage passage) async {
    final reasonController = TextEditingController();
    final reason = await showDialog<String>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Annullare il passaggio?'),
        content: TextField(
          controller: reasonController,
          decoration: const InputDecoration(
            labelText: 'Motivazione (facoltativa)',
            border: OutlineInputBorder(),
          ),
          maxLines: 2,
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('Indietro'),
          ),
          FilledButton(
            onPressed: () =>
                Navigator.of(context).pop(reasonController.text.trim()),
            child: const Text('Annulla passaggio'),
          ),
        ],
      ),
    );
    reasonController.dispose();
    if (reason == null) {
      return;
    }
    await _controller.cancelPassage(passageId: passage.id, reason: reason);
  }

  Future<void> _showCorrectionHistory(RacePassage passage) async {
    final corrections = await _controller.getCorrectionHistory(passage.id);
    final attributionCorrections = await _controller
        .getAttributionCorrectionHistory(passage.id);
    if (!mounted) {
      return;
    }
    await showDialog<void>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(
          'Cronologia pettorale ${passage.participant.participation.bibNumber}',
        ),
        content: SizedBox(
          width: 420,
          child: corrections.isEmpty && attributionCorrections.isEmpty
              ? const Text('Nessuna correzione registrata.')
              : ListView(
                  shrinkWrap: true,
                  children: [
                    Text(
                      'Timestamp originale: ${_formatDateTime(passage.recordedAt)}',
                    ),
                    const Divider(),
                    if (corrections.isNotEmpty) ...[
                      Text(
                        'Correzioni timestamp',
                        style: Theme.of(context).textTheme.titleSmall,
                      ),
                      for (final correction in corrections)
                        ListTile(
                          contentPadding: EdgeInsets.zero,
                          title: Text(
                            '${_formatDateTime(correction.previousRecordedAt)} → '
                            '${_formatDateTime(correction.correctedRecordedAt)}',
                          ),
                          subtitle: Text(
                            'Corretto il ${_formatDateTime(correction.correctedAt)}'
                            '${correction.reason == null ? '' : '\n${correction.reason}'}',
                          ),
                        ),
                    ],
                    if (attributionCorrections.isNotEmpty) ...[
                      Text(
                        'Riassegnazioni pettorale',
                        style: Theme.of(context).textTheme.titleSmall,
                      ),
                      for (final correction in attributionCorrections)
                        ListTile(
                          contentPadding: EdgeInsets.zero,
                          title: Text(
                            '#${correction.previousBibNumber} · '
                            '${correction.previousAthleteName} → '
                            '#${correction.newBibNumber} · '
                            '${correction.newAthleteName}',
                          ),
                          subtitle: Text(
                            'Corretto il ${_formatDateTime(correction.correctedAt)}'
                            '\nNumerazione passaggio: '
                            '${correction.previousPassageNumber} → '
                            '${correction.newPassageNumber}',
                          ),
                        ),
                    ],
                  ],
                ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('Chiudi'),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _controller,
      builder: (context, _) => Scaffold(
        appBar: AppBar(title: Text('Cronometraggio · ${widget.race.name}')),
        body: SafeArea(
          top: false,
          child: _controller.isLoading && _controller.participants.isEmpty
              ? const Center(child: CircularProgressIndicator())
              : LayoutBuilder(
                  builder: (context, constraints) {
                    if (constraints.maxWidth >= 820) {
                      return _buildWideLayout();
                    }
                    return _buildCompactLayout();
                  },
                ),
        ),
      ),
    );
  }

  Widget _buildWideLayout() {
    return Padding(
      padding: const EdgeInsets.all(24),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 360,
            child: ListView(
              children: [
                _buildClockCard(),
                const SizedBox(height: 12),
                _buildBibEntryCard(),
                const SizedBox(height: 12),
                _buildProgressCard(),
              ],
            ),
          ),
          const SizedBox(width: 24),
          Expanded(child: _buildPassageList()),
        ],
      ),
    );
  }

  Widget _buildCompactLayout() {
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 12, 16, 16),
      child: Column(
        children: [
          _buildClockCard(compact: true),
          const SizedBox(height: 10),
          _buildBibEntryCard(),
          const SizedBox(height: 10),
          _buildProgressCard(),
          const SizedBox(height: 8),
          Expanded(child: _buildPassageList()),
        ],
      ),
    );
  }

  Widget _buildClockCard({bool compact = false}) {
    return _TimingCard(
      child: Row(
        children: [
          const Icon(Icons.timer_rounded, color: AppTheme.orange, size: 32),
          const SizedBox(width: 14),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  _statusLabel(_controller.race.status),
                  style: Theme.of(context).textTheme.titleSmall,
                ),
                FittedBox(
                  fit: BoxFit.scaleDown,
                  alignment: Alignment.centerLeft,
                  child: Text(
                    _formatElapsed(_controller.elapsed),
                    style: Theme.of(context).textTheme.displaySmall?.copyWith(
                      fontSize: compact ? 38 : 46,
                      fontWeight: FontWeight.w800,
                      color: AppTheme.charcoal,
                      fontFeatures: const [FontFeature.tabularFigures()],
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildBibEntryCard() {
    final isRunning = _controller.race.status == RaceStatus.running;
    return _TimingCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            'Registra passaggio',
            style: Theme.of(context).textTheme.titleMedium
                ?.copyWith(fontWeight: FontWeight.w700),
          ),
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(
                child: TextField(
                  controller: _bibController,
                  focusNode: _bibFocusNode,
                  autofocus: isRunning,
                  enabled: isRunning && !_controller.isRecording,
                  keyboardType: TextInputType.number,
                  textInputAction: TextInputAction.done,
                  autocorrect: false,
                  enableSuggestions: false,
                  decoration: const InputDecoration(
                    labelText: 'Numero pettorale',
                    hintText: 'Es. 007',
                    border: OutlineInputBorder(),
                    prefixIcon: Icon(Icons.confirmation_number_outlined),
                  ),
                  onSubmitted: (_) => _recordPassage(),
                ),
              ),
              const SizedBox(width: 10),
              SizedBox(
                height: 56,
                child: FilledButton(
                  onPressed: isRunning && !_controller.isRecording
                      ? _recordPassage
                      : null,
                  child: _controller.isRecording
                      ? const SizedBox.square(
                          dimension: 20,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : const Icon(Icons.add_rounded),
                ),
              ),
            ],
          ),
          if (_controller.feedback case final feedback?) ...[
            const SizedBox(height: 10),
            Text(feedback, style: TextStyle(color: Colors.green.shade800)),
          ],
          if (_controller.error case final error?) ...[
            const SizedBox(height: 10),
            Text(
              error,
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
          ],
          if (!isRunning) ...[
            const SizedBox(height: 10),
            Text(
              _controller.race.status == RaceStatus.finished
                  ? 'Gara terminata: puoi consultare e correggere lo storico.'
                  : 'Avvia la gara dalla dashboard per registrare passaggi.',
              style: Theme.of(context).textTheme.bodySmall,
            ),
          ],
        ],
      ),
    );
  }

  Widget _buildProgressCard() {
    final completed = _controller.progress.values.fold<int>(
      0,
      (total, entry) => total + entry.completedLaps,
    );
    return _TimingCard(
      child: Row(
        children: [
          const Icon(Icons.flag_outlined, color: AppTheme.orange),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              '${_controller.participants.length} atleti · '
              '$completed giri completati',
              style: Theme.of(context).textTheme.bodyMedium,
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildPassageList() {
    if (_controller.error != null && _controller.participants.isEmpty) {
      return Center(child: Text(_controller.error!));
    }
    if (_controller.recentPassages.isEmpty) {
      return const Center(child: Text('Nessun passaggio registrato.'));
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 4, 4, 10),
          child: Text(
            'Ultimi passaggi',
            style: Theme.of(context).textTheme.titleMedium
                ?.copyWith(fontWeight: FontWeight.w700),
          ),
        ),
        Expanded(
          child: ListView.separated(
            itemCount: _controller.recentPassages.length,
            separatorBuilder: (_, _) => const SizedBox(height: 6),
            itemBuilder: (context, index) {
              final passage = _controller.recentPassages[index];
              return _PassageTile(
                passage: passage,
                timing: _controller.passageTimings[passage.id],
                onCorrect: () => _correctPassage(passage),
                onReassign: () => _reassignPassage(passage),
                onCancel: () => _cancelPassage(passage),
                onHistory: () => _showCorrectionHistory(passage),
              );
            },
          ),
        ),
      ],
    );
  }
}

class _ReassignPassageDialog extends StatefulWidget {
  const _ReassignPassageDialog({
    required this.passage,
    required this.findRegisteredParticipant,
  });

  final RacePassage passage;
  final RaceParticipant? Function(String bibNumber) findRegisteredParticipant;

  @override
  State<_ReassignPassageDialog> createState() => _ReassignPassageDialogState();
}

class _ReassignPassageDialogState extends State<_ReassignPassageDialog> {
  final _bibController = TextEditingController();

  @override
  void dispose() {
    _bibController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final candidate = widget.findRegisteredParticipant(_bibController.text);
    final sameParticipant =
        candidate?.participation.id ==
        widget.passage.participant.participation.id;
    return AlertDialog(
      title: const Text('Correggi pettorale'),
      content: SizedBox(
        width: 420,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Attuale: #${widget.passage.participant.participation.bibNumber} · '
              '${widget.passage.participant.athlete.fullName}',
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _bibController,
              autocorrect: false,
              enableSuggestions: false,
              decoration: const InputDecoration(
                labelText: 'Nuovo numero pettorale',
                border: OutlineInputBorder(),
              ),
              onChanged: (_) => setState(() {}),
            ),
            if (candidate != null) ...[
              const SizedBox(height: 12),
              Text(
                sameParticipant
                    ? 'Il passaggio è già assegnato a questa iscrizione.'
                    : 'Atleta trovato',
                style: Theme.of(context).textTheme.titleSmall,
              ),
              Text(
                '#${candidate.participation.bibNumber} · '
                '${candidate.athlete.fullName}',
              ),
            ] else if (_bibController.text.trim().isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                'Nessuna iscrizione attiva con questo pettorale in questa gara.',
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Indietro'),
        ),
        FilledButton(
          onPressed: candidate != null && !sameParticipant
              ? () =>
                    Navigator.of(context).pop(candidate.participation.bibNumber)
              : null,
          child: const Text('Conferma correzione'),
        ),
      ],
    );
  }
}

class _PassageTile extends StatelessWidget {
  const _PassageTile({
    required this.passage,
    required this.timing,
    required this.onCorrect,
    required this.onReassign,
    required this.onCancel,
    required this.onHistory,
  });

  final RacePassage passage;
  final RacePassageTiming? timing;
  final VoidCallback onCorrect;
  final VoidCallback onReassign;
  final VoidCallback onCancel;
  final VoidCallback onHistory;

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: EdgeInsets.zero,
      child: ListTile(
        leading: CircleAvatar(
          backgroundColor: passage.isCancelled
              ? Colors.grey.shade200
              : AppTheme.orange.withValues(alpha: 0.12),
          foregroundColor: passage.isCancelled ? Colors.grey : AppTheme.orange,
          child: Text('${passage.passageNumber}'),
        ),
        title: Text(
          '#${passage.participant.participation.bibNumber} · '
          '${passage.participant.athlete.fullName}',
          style: passage.isCancelled
              ? const TextStyle(decoration: TextDecoration.lineThrough)
              : null,
        ),
        subtitle: _buildPassageDetails(context),
        isThreeLine: !passage.isCancelled,
        trailing: PopupMenuButton<String>(
          tooltip: 'Azioni passaggio',
          onSelected: (action) {
            if (action == 'correct') {
              onCorrect();
            } else if (action == 'reassign') {
              onReassign();
            } else if (action == 'history') {
              onHistory();
            } else if (action == 'cancel') {
              onCancel();
            }
          },
          itemBuilder: (context) => [
            if (!passage.isCancelled)
              const PopupMenuItem(
                value: 'correct',
                child: Text('Correggi timestamp'),
              ),
            if (!passage.isCancelled)
              const PopupMenuItem(
                value: 'reassign',
                child: Text('Correggi pettorale'),
              ),
            const PopupMenuItem(
              value: 'history',
              child: Text('Cronologia correzioni'),
            ),
            if (!passage.isCancelled)
              const PopupMenuItem(
                value: 'cancel',
                child: Text('Annulla passaggio'),
              ),
          ],
        ),
      ),
    );
  }

  Widget _buildPassageDetails(BuildContext context) {
    if (passage.isCancelled) {
      return Text(
        'Annullato'
        '${passage.cancellationReason == null ? '' : ' · ${passage.cancellationReason}'}'
        '${passage.correctedAt == null ? '' : '\nCorretto il ${_formatDateTime(passage.correctedAt!)}'}',
      );
    }

    final currentTiming = timing;
    if (currentTiming == null) {
      return const Text('Tempi non disponibili');
    }
    final primaryLabel = currentTiming.isAfterFinish
        ? 'Dopo l’arrivo · intervallo: '
              '${_formatDuration(currentTiming.intervalDuration)}'
        : currentTiming.isFinish
        ? 'ARRIVO · tempo giro: ${_formatDuration(currentTiming.lapDuration)}'
        : 'Giro ${currentTiming.lapNumber} · tempo giro: '
              '${_formatDuration(currentTiming.lapDuration)}';
    final secondaryDetails = <String>[
      if (!currentTiming.isFinish && !currentTiming.isAfterFinish)
        'Giri: ${currentTiming.lapNumber}',
      'Tempo gara: ${_formatDuration(currentTiming.raceDuration)}',
      'Distanza: ${currentTiming.distanceKm.toStringAsFixed(2)} km',
      'Ora: ${_formatDateTime(passage.effectiveRecordedAt)}',
    ];

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(
          primaryLabel,
          style: Theme.of(context).textTheme.titleSmall
              ?.copyWith(color: AppTheme.charcoal, fontWeight: FontWeight.w700),
        ),
        const SizedBox(height: 4),
        Wrap(
          spacing: 12,
          runSpacing: 4,
          children: [
            for (final detail in secondaryDetails)
              Text(detail, style: Theme.of(context).textTheme.bodySmall),
          ],
        ),
        if (passage.correctedAt != null) ...[
          const SizedBox(height: 4),
          Text(
            'Corretto il ${_formatDateTime(passage.correctedAt!)}',
            style: Theme.of(context).textTheme.bodySmall,
          ),
        ],
      ],
    );
  }
}

class _TimingCard extends StatelessWidget {
  const _TimingCard({required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFFE9E9E6)),
      ),
      child: child,
    );
  }
}

String _statusLabel(RaceStatus status) {
  return switch (status) {
    RaceStatus.notStarted => 'Non avviata',
    RaceStatus.running => 'In corso',
    RaceStatus.finished => 'Terminata',
    RaceStatus.cancelled => 'Annullata',
  };
}

String _formatElapsed(Duration duration) {
  final hours = duration.inHours.toString().padLeft(2, '0');
  final minutes = duration.inMinutes.remainder(60).toString().padLeft(2, '0');
  final seconds = duration.inSeconds.remainder(60).toString().padLeft(2, '0');
  return '$hours:$minutes:$seconds';
}

String _formatDuration(Duration? duration) {
  if (duration == null) {
    return '—';
  }
  final totalCentiseconds = duration.inMicroseconds.abs() ~/ 10000;
  final hours = (totalCentiseconds ~/ 360000).toString().padLeft(2, '0');
  final minutes = (totalCentiseconds ~/ 6000 % 60).toString().padLeft(2, '0');
  final seconds = (totalCentiseconds ~/ 100 % 60).toString().padLeft(2, '0');
  final centiseconds = (totalCentiseconds % 100).toString().padLeft(2, '0');
  final sign = duration.isNegative ? '-' : '';
  return '$sign$hours:$minutes:$seconds.$centiseconds';
}

String _formatDateTime(DateTime dateTime) {
  final local = dateTime.toLocal();
  final day = local.day.toString().padLeft(2, '0');
  final month = local.month.toString().padLeft(2, '0');
  final hour = local.hour.toString().padLeft(2, '0');
  final minute = local.minute.toString().padLeft(2, '0');
  final second = local.second.toString().padLeft(2, '0');
  return '$day/$month/${local.year} $hour:$minute:$second';
}
