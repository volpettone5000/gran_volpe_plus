import 'package:material_ui/material_ui.dart';

import '../../../theme/app_theme.dart';
import '../domain/race.dart';
import '../domain/race_configuration.dart';
import '../domain/race_repository.dart';
import 'race_archive_screen.dart';

class RaceDashboardScreen extends StatelessWidget {
  const RaceDashboardScreen({
    super.key,
    required this.repository,
    required this.race,
  });

  final RaceRepository repository;
  final Race race;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Dashboard gara'),
        actions: [
          IconButton(
            tooltip: 'Archivio gare',
            onPressed: () {
              Navigator.of(context).push(
                MaterialPageRoute<void>(
                  builder: (_) => RaceArchiveScreen(repository: repository),
                ),
              );
            },
            icon: const Icon(Icons.archive_outlined),
          ),
        ],
      ),
      body: SafeArea(
        top: false,
        child: LayoutBuilder(
          builder: (context, constraints) {
            final padding = constraints.maxWidth < 600 ? 20.0 : 32.0;
            return SingleChildScrollView(
              padding: EdgeInsets.fromLTRB(padding, 16, padding, 32),
              child: Center(
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 900),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        race.name,
                        style: Theme.of(context).textTheme.headlineSmall
                            ?.copyWith(
                              color: AppTheme.charcoal,
                              fontWeight: FontWeight.w700,
                            ),
                      ),
                      const SizedBox(height: 8),
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          _DetailChip(
                            icon: Icons.flag_outlined,
                            label: _raceTypeLabel(race.type),
                          ),
                          _DetailChip(
                            icon: Icons.straighten_rounded,
                            label: race.type == RaceType.singleLap
                                ? '${race.distanceKm} km percorso'
                                : '${race.distanceKm} km per giro',
                          ),
                          _DetailChip(
                            icon: Icons.event_outlined,
                            label: race.date == null
                                ? 'Data non indicata'
                                : _formatDate(race.date!),
                          ),
                        ],
                      ),
                      const SizedBox(height: 24),
                      _DashboardCard(
                        title: 'Stato della gara',
                        child: Row(
                          children: [
                            const Icon(
                              Icons.radio_button_checked_rounded,
                              color: AppTheme.orange,
                            ),
                            const SizedBox(width: 10),
                            Text(
                              _statusLabel(race.status),
                              style: Theme.of(context).textTheme.titleMedium
                                  ?.copyWith(fontWeight: FontWeight.w700),
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(height: 16),
                      _DashboardCard(
                        title: 'Cronometraggio',
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              '00:00:00',
                              style: Theme.of(context).textTheme.displaySmall
                                  ?.copyWith(
                                    color: AppTheme.charcoal,
                                    fontWeight: FontWeight.w700,
                                    fontFeatures: const [
                                      FontFeature.tabularFigures(),
                                    ],
                                  ),
                            ),
                            const SizedBox(height: 12),
                            SizedBox(
                              width: double.infinity,
                              child: FilledButton.icon(
                                onPressed: null,
                                icon: const Icon(Icons.play_arrow_rounded),
                                label: const Text('Avvia cronometraggio'),
                              ),
                            ),
                            const SizedBox(height: 8),
                            Text(
                              'Il cronometraggio sarà disponibile in una prossima versione.',
                              style: Theme.of(context).textTheme.bodySmall
                                  ?.copyWith(color: Colors.black54),
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(height: 16),
                      Row(
                        children: [
                          Expanded(
                            child: _DashboardCard(
                              title: 'Atleti',
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    '0',
                                    style: Theme.of(context)
                                        .textTheme
                                        .headlineMedium
                                        ?.copyWith(fontWeight: FontWeight.w700),
                                  ),
                                  const Text('iscritti'),
                                ],
                              ),
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: _DashboardCard(
                              title: 'Passaggi',
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    '0',
                                    style: Theme.of(context)
                                        .textTheme
                                        .headlineMedium
                                        ?.copyWith(fontWeight: FontWeight.w700),
                                  ),
                                  const Text('registrati'),
                                ],
                              ),
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 16),
                      _DashboardCard(
                        title: 'Gestione atleti',
                        child: Row(
                          children: [
                            const Expanded(
                              child: Text(
                                'Aggiungi atleti e assegna i pettorali.',
                              ),
                            ),
                            OutlinedButton(
                              onPressed: () {
                                ScaffoldMessenger.of(context).showSnackBar(
                                  const SnackBar(
                                    content: Text(
                                      'La gestione atleti sarà disponibile in una prossima versione.',
                                    ),
                                  ),
                                );
                              },
                              child: const Text('Apri'),
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(height: 16),
                      _DashboardCard(
                        title: 'Acquisizione video',
                        child: Row(
                          children: [
                            const Icon(
                              Icons.videocam_outlined,
                              color: AppTheme.orange,
                            ),
                            const SizedBox(width: 12),
                            Expanded(
                              child: Text(
                                _captureModeLabel(race.captureMode),
                                style: Theme.of(context).textTheme.bodyLarge,
                              ),
                            ),
                            TextButton(
                              onPressed: () {
                                showDialog<void>(
                                  context: context,
                                  builder: (context) => AlertDialog(
                                    title: const Text('Acquisizione video'),
                                    content: Text(
                                      '${_captureModeLabel(race.captureMode)}\n\nLa connessione video non è ancora attiva.',
                                    ),
                                    actions: [
                                      TextButton(
                                        onPressed: () =>
                                            Navigator.of(context).pop(),
                                        child: const Text('Chiudi'),
                                      ),
                                    ],
                                  ),
                                );
                              },
                              child: const Text('Configura'),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            );
          },
        ),
      ),
    );
  }
}

class _DashboardCard extends StatelessWidget {
  const _DashboardCard({required this.title, required this.child});

  final String title;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(20),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: const Color(0xFFE9E9E6)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            title,
            style: Theme.of(context).textTheme.titleMedium?.copyWith(
              color: AppTheme.charcoal,
              fontWeight: FontWeight.w700,
            ),
          ),
          const SizedBox(height: 14),
          child,
        ],
      ),
    );
  }
}

class _DetailChip extends StatelessWidget {
  const _DetailChip({required this.icon, required this.label});

  final IconData icon;
  final String label;

  @override
  Widget build(BuildContext context) {
    return Chip(
      avatar: Icon(icon, size: 18),
      label: Text(label),
      visualDensity: VisualDensity.compact,
    );
  }
}

String _raceTypeLabel(RaceType type) {
  return type == RaceType.singleLap ? 'Giro unico' : 'Circuito';
}

String _statusLabel(RaceStatus status) {
  return switch (status) {
    RaceStatus.notStarted => 'Non avviata',
    RaceStatus.running => 'In corso',
    RaceStatus.finished => 'Terminata',
    RaceStatus.cancelled => 'Annullata',
  };
}

String _captureModeLabel(CaptureMode mode) {
  return switch (mode) {
    CaptureMode.smartphoneMainCamera => 'Fotocamera smartphone principale',
    CaptureMode.secondSmartphoneWifi => 'Secondo smartphone via Wi-Fi',
    CaptureMode.externalWifiCamera => 'Telecamera esterna Wi-Fi',
  };
}

String _formatDate(DateTime date) {
  final day = date.day.toString().padLeft(2, '0');
  final month = date.month.toString().padLeft(2, '0');
  return '$day/$month/${date.year}';
}
