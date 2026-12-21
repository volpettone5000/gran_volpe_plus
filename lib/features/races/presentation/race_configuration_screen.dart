import 'package:material_ui/material_ui.dart';

import '../../../theme/app_theme.dart';
import '../../athletes/domain/athlete_repository.dart';
import '../application/race_creation_controller.dart';
import '../application/race_configuration_controller.dart';
import '../domain/race_configuration.dart';
import '../domain/race_passage_repository.dart';
import '../domain/race_participation_repository.dart';
import '../domain/race_repository.dart';
import 'race_dashboard_screen.dart';

class RaceConfigurationScreen extends StatefulWidget {
  const RaceConfigurationScreen({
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
  State<RaceConfigurationScreen> createState() =>
      _RaceConfigurationScreenState();
}

class _RaceConfigurationScreenState extends State<RaceConfigurationScreen> {
  final _formKey = GlobalKey<FormState>();
  late final RaceConfigurationController _controller;
  late final RaceCreationController _creationController;

  @override
  void initState() {
    super.initState();
    _controller = RaceConfigurationController();
    _creationController = RaceCreationController(widget.repository);
  }

  @override
  void dispose() {
    _controller.dispose();
    _creationController.dispose();
    super.dispose();
  }

  Future<void> _selectDate() async {
    final today = DateTime.now();
    final selected = await showDatePicker(
      context: context,
      initialDate: _controller.date ?? today,
      firstDate: DateTime(2000),
      lastDate: DateTime(2100),
    );
    if (selected != null) {
      _controller.updateDate(selected);
    }
  }

  Future<void> _createRace() async {
    final configuration = _controller.createConfiguration();
    _formKey.currentState!.validate();
    if (configuration == null) {
      return;
    }

    try {
      final race = await _creationController.create(configuration);
      if (!mounted) {
        return;
      }
      await Navigator.of(context).pushReplacement(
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
    } catch (error) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Salvataggio della gara non riuscito: $error'),
          ),
        );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: Listenable.merge([_controller, _creationController]),
      builder: (context, _) {
        return Scaffold(
          appBar: AppBar(
            leading: IconButton(
              tooltip: 'Torna alla home',
              onPressed: () => Navigator.of(context).maybePop(),
              icon: const Icon(Icons.arrow_back_rounded),
            ),
            title: const Text('Nuova gara'),
          ),
          body: SafeArea(
            top: false,
            child: LayoutBuilder(
              builder: (context, constraints) {
                final horizontalPadding = constraints.maxWidth < 600
                    ? 20.0
                    : 32.0;
                return SingleChildScrollView(
                  padding: EdgeInsets.fromLTRB(
                    horizontalPadding,
                    16,
                    horizontalPadding,
                    32,
                  ),
                  child: Center(
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(maxWidth: 760),
                      child: Form(
                        key: _formKey,
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              'Configura la gara',
                              style: Theme.of(context).textTheme.headlineSmall
                                  ?.copyWith(
                                    color: AppTheme.charcoal,
                                    fontWeight: FontWeight.w700,
                                  ),
                            ),
                            const SizedBox(height: 8),
                            Text(
                              'Inserisci i dettagli per preparare la tua prossima corsa.',
                              style: Theme.of(context).textTheme.bodyLarge
                                  ?.copyWith(color: Colors.black54),
                            ),
                            const SizedBox(height: 24),
                            _SectionCard(
                              title: 'Dettagli della gara',
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  TextFormField(
                                    decoration: const InputDecoration(
                                      labelText: 'Nome della gara *',
                                      hintText: 'Es. Granfondo delle colline',
                                      border: OutlineInputBorder(),
                                    ),
                                    textCapitalization:
                                        TextCapitalization.sentences,
                                    onChanged: _controller.updateName,
                                    validator: (_) => _controller.nameError,
                                  ),
                                  const SizedBox(height: 16),
                                  Text(
                                    'Data della gara',
                                    style: Theme.of(context)
                                        .textTheme
                                        .titleSmall
                                        ?.copyWith(fontWeight: FontWeight.w600),
                                  ),
                                  const SizedBox(height: 8),
                                  OutlinedButton.icon(
                                    onPressed: _selectDate,
                                    icon: const Icon(
                                      Icons.calendar_today_outlined,
                                    ),
                                    label: Text(
                                      _controller.date == null
                                          ? 'Seleziona data'
                                          : _formatDate(_controller.date!),
                                    ),
                                  ),
                                  const SizedBox(height: 20),
                                  _ChoiceField<RaceType>(
                                    title: 'Tipologia',
                                    selected: _controller.type,
                                    options: const [
                                      (RaceType.singleLap, 'Gara a giro unico'),
                                      (RaceType.circuit, 'Gara a circuito'),
                                    ],
                                    onSelected: _controller.updateType,
                                  ),
                                  const SizedBox(height: 20),
                                  TextFormField(
                                    decoration: InputDecoration(
                                      labelText:
                                          _controller.type == RaceType.singleLap
                                          ? 'Lunghezza del percorso (km) *'
                                          : 'Lunghezza del singolo giro (km) *',
                                      hintText:
                                          _controller.type == RaceType.singleLap
                                          ? 'Es. 120'
                                          : 'Es. 2,5',
                                      helperText:
                                          _controller.type == RaceType.singleLap
                                          ? 'Distanza totale del percorso.'
                                          : 'Distanza di un singolo giro.',
                                      border: const OutlineInputBorder(),
                                    ),
                                    keyboardType:
                                        const TextInputType.numberWithOptions(
                                          decimal: true,
                                        ),
                                    onChanged: _controller.updateDistance,
                                    validator: (_) => _controller.distanceError,
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(height: 16),
                            _SectionCard(
                              title: 'Modalità di gara',
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  _ChoiceField<RaceMode>(
                                    title: 'La gara è basata su',
                                    selected: _controller.mode,
                                    options: const [
                                      (RaceMode.distance, 'Distanza'),
                                      (RaceMode.duration, 'Durata'),
                                    ],
                                    onSelected: _controller.updateMode,
                                  ),
                                  if (_controller.mode ==
                                      RaceMode.duration) ...[
                                    const SizedBox(height: 20),
                                    TextFormField(
                                      decoration: const InputDecoration(
                                        labelText: 'Durata prevista (ore) *',
                                        hintText: 'Es. 3 o 6',
                                        border: OutlineInputBorder(),
                                      ),
                                      keyboardType: TextInputType.number,
                                      onChanged: _controller.updateDuration,
                                      validator: (_) =>
                                          _controller.durationError,
                                    ),
                                  ],
                                ],
                              ),
                            ),
                            const SizedBox(height: 16),
                            _SectionCard(
                              title: 'Modalità di acquisizione',
                              child: _ChoiceField<CaptureMode>(
                                title: 'Seleziona la sorgente video',
                                selected: _controller.captureMode,
                                options: const [
                                  (
                                    CaptureMode.smartphoneMainCamera,
                                    'Fotocamera smartphone principale',
                                  ),
                                  (
                                    CaptureMode.secondSmartphoneWifi,
                                    'Secondo smartphone via Wi-Fi',
                                  ),
                                  (
                                    CaptureMode.externalWifiCamera,
                                    'Telecamera esterna Wi-Fi',
                                  ),
                                ],
                                onSelected: _controller.updateCaptureMode,
                              ),
                            ),
                            const SizedBox(height: 24),
                            SizedBox(
                              width: double.infinity,
                              child: FilledButton.icon(
                                onPressed: _creationController.isSaving
                                    ? null
                                    : _createRace,
                                icon: const Icon(Icons.flag_rounded),
                                label: Text(
                                  _creationController.isSaving
                                      ? 'Salvataggio...'
                                      : 'Crea gara',
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                );
              },
            ),
          ),
        );
      },
    );
  }
}

class _SectionCard extends StatelessWidget {
  const _SectionCard({required this.title, required this.child});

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
          const SizedBox(height: 16),
          child,
        ],
      ),
    );
  }
}

class _ChoiceField<T> extends StatelessWidget {
  const _ChoiceField({
    required this.title,
    required this.selected,
    required this.options,
    required this.onSelected,
  });

  final String title;
  final T selected;
  final List<(T, String)> options;
  final ValueChanged<T> onSelected;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          title,
          style: Theme.of(context).textTheme.titleSmall
              ?.copyWith(fontWeight: FontWeight.w600),
        ),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            for (final option in options)
              ChoiceChip(
                label: Text(option.$2),
                selected: selected == option.$1,
                onSelected: (_) => onSelected(option.$1),
              ),
          ],
        ),
      ],
    );
  }
}

String _formatDate(DateTime date) {
  final day = date.day.toString().padLeft(2, '0');
  final month = date.month.toString().padLeft(2, '0');
  return '$day/$month/${date.year}';
}
