import 'package:material_ui/material_ui.dart';

import '../../../theme/app_theme.dart';
import '../../athletes/domain/athlete_repository.dart';
import '../application/race_archive_controller.dart';
import '../domain/race.dart';
import '../domain/race_passage_repository.dart';
import '../domain/race_participation_repository.dart';
import '../domain/race_repository.dart';
import 'race_dashboard_screen.dart';

class RaceArchiveScreen extends StatefulWidget {
  const RaceArchiveScreen({
    super.key,
    required this.repository,
    required this.athleteRepository,
    required this.participationRepository,
    required this.passageRepository,
  });

  final RaceRepository repository;
  final AthleteRepository athleteRepository;
  final RaceParticipationRepository participationRepository;
  final RacePassageRepository passageRepository;

  @override
  State<RaceArchiveScreen> createState() => _RaceArchiveScreenState();
}

class _RaceArchiveScreenState extends State<RaceArchiveScreen> {
  late final RaceArchiveController _controller;

  @override
  void initState() {
    super.initState();
    _controller = RaceArchiveController(widget.repository)..load();
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Archivio gare')),
      body: AnimatedBuilder(
        animation: _controller,
        builder: (context, _) {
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
          if (_controller.races.isEmpty) {
            return const Center(
              child: Text('Non ci sono ancora gare salvate.'),
            );
          }

          return ListView.separated(
            padding: const EdgeInsets.all(20),
            itemCount: _controller.races.length,
            separatorBuilder: (_, _) => const SizedBox(height: 10),
            itemBuilder: (context, index) {
              final race = _controller.races[index];
              return _RaceArchiveTile(
                race: race,
                onTap: () {
                  Navigator.of(context).push(
                    MaterialPageRoute<void>(
                      builder: (_) => RaceDashboardScreen(
                        repository: widget.repository,
                        athleteRepository: widget.athleteRepository,
                        participationRepository: widget.participationRepository,
                        passageRepository: widget.passageRepository,
                        race: race,
                      ),
                    ),
                  );
                },
              );
            },
          );
        },
      ),
    );
  }
}

class _RaceArchiveTile extends StatelessWidget {
  const _RaceArchiveTile({required this.race, required this.onTap});

  final Race race;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: Colors.white,
      borderRadius: BorderRadius.circular(16),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(16),
        child: Container(
          padding: const EdgeInsets.all(18),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(16),
            border: Border.all(color: const Color(0xFFE9E9E6)),
          ),
          child: Row(
            children: [
              Container(
                width: 44,
                height: 44,
                decoration: BoxDecoration(
                  color: AppTheme.orange.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: const Icon(
                  Icons.emoji_events_outlined,
                  color: AppTheme.orange,
                ),
              ),
              const SizedBox(width: 14),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      race.name,
                      style: Theme.of(context).textTheme.titleMedium
                          ?.copyWith(fontWeight: FontWeight.w700),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      '${race.distanceKm} km · ${_archiveStatus(race.status)}',
                      style: Theme.of(context).textTheme.bodySmall
                          ?.copyWith(color: Colors.black54),
                    ),
                  ],
                ),
              ),
              const Icon(Icons.chevron_right_rounded),
            ],
          ),
        ),
      ),
    );
  }
}

String _archiveStatus(RaceStatus status) {
  return switch (status) {
    RaceStatus.notStarted => 'Non avviata',
    RaceStatus.running => 'In corso',
    RaceStatus.finished => 'Terminata',
    RaceStatus.cancelled => 'Annullata',
  };
}
