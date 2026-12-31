import 'package:material_ui/material_ui.dart';

import '../../../theme/app_theme.dart';

class HomeScreen extends StatelessWidget {
  const HomeScreen({
    super.key,
    this.onCreateRace,
    this.onOpenArchive,
    this.onOpenAthletes,
    this.onOpenCapturePairing,
    this.onOpenCaptureCamera,
    this.onOpenCameraDiagnostics,
  });

  final ValueChanged<BuildContext>? onCreateRace;
  final ValueChanged<BuildContext>? onOpenArchive;
  final ValueChanged<BuildContext>? onOpenAthletes;
  final ValueChanged<BuildContext>? onOpenCapturePairing;
  final ValueChanged<BuildContext>? onOpenCaptureCamera;
  final ValueChanged<BuildContext>? onOpenCameraDiagnostics;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: LayoutBuilder(
          builder: (context, constraints) {
            final isCompact = constraints.maxWidth < 640;

            return SingleChildScrollView(
              padding: EdgeInsets.symmetric(
                horizontal: isCompact ? 20 : 40,
                vertical: isCompact ? 20 : 32,
              ),
              child: Center(
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 1120),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      const _BrandHeader(),
                      SizedBox(height: isCompact ? 36 : 52),
                      Text(
                        'La tua prossima gara, in un attimo.',
                        style: Theme.of(context).textTheme.headlineSmall
                            ?.copyWith(
                              color: AppTheme.charcoal,
                              fontWeight: FontWeight.w700,
                            ),
                      ),
                      const SizedBox(height: 10),
                      Text(
                        'Tutto quello che ti serve per organizzare le tue gare.',
                        style: Theme.of(context).textTheme.bodyLarge
                            ?.copyWith(color: Colors.black54),
                      ),
                      SizedBox(height: isCompact ? 24 : 32),
                      _NewRaceCard(
                        isCompact: isCompact,
                        onCreateRace: onCreateRace == null
                            ? null
                            : () => onCreateRace!(context),
                      ),
                      SizedBox(height: isCompact ? 32 : 40),
                      Text(
                        'I tuoi strumenti',
                        style: Theme.of(context).textTheme.titleLarge?.copyWith(
                          color: AppTheme.charcoal,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                      const SizedBox(height: 16),
                      _SectionsGrid(
                        onOpenArchive: onOpenArchive == null
                            ? null
                            : () => onOpenArchive!(context),
                        onOpenAthletes: onOpenAthletes == null
                            ? null
                            : () => onOpenAthletes!(context),
                        onOpenCapturePairing: onOpenCapturePairing == null
                            ? null
                            : () => onOpenCapturePairing!(context),
                        onOpenCaptureCamera: onOpenCaptureCamera == null
                            ? null
                            : () => onOpenCaptureCamera!(context),
                      ),
                      if (onOpenCameraDiagnostics != null) ...[
                        const SizedBox(height: 16),
                        Align(
                          alignment: Alignment.centerLeft,
                          child: OutlinedButton.icon(
                            onPressed: () => onOpenCameraDiagnostics!(context),
                            icon: const Icon(Icons.developer_mode_outlined),
                            label: const Text('Diagnostica camera · sviluppo'),
                          ),
                        ),
                      ],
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

class _BrandHeader extends StatelessWidget {
  const _BrandHeader();

  @override
  Widget build(BuildContext context) {
    return Row(
      children: [
        Container(
          width: 48,
          height: 48,
          decoration: BoxDecoration(
            color: AppTheme.orange,
            borderRadius: BorderRadius.circular(14),
          ),
          child: const Icon(Icons.flag_rounded, color: Colors.white, size: 27),
        ),
        const SizedBox(width: 14),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'GRAN VOLPE PLUS',
                style: Theme.of(context).textTheme.titleMedium?.copyWith(
                  color: AppTheme.charcoal,
                  fontWeight: FontWeight.w800,
                  letterSpacing: 0.7,
                ),
              ),
              const SizedBox(height: 2),
              Text(
                'by VolpeLabs',
                style: Theme.of(context).textTheme.bodySmall
                    ?.copyWith(color: Colors.black54, letterSpacing: 0.2),
              ),
            ],
          ),
        ),
      ],
    );
  }
}

class _NewRaceCard extends StatelessWidget {
  const _NewRaceCard({required this.isCompact, required this.onCreateRace});

  final bool isCompact;
  final VoidCallback? onCreateRace;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      padding: EdgeInsets.all(isCompact ? 24 : 36),
      decoration: BoxDecoration(
        color: AppTheme.charcoal,
        borderRadius: BorderRadius.circular(24),
      ),
      child: Stack(
        children: [
          Positioned(
            right: -44,
            top: -72,
            child: Container(
              width: 210,
              height: 210,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                border: Border.all(
                  color: Colors.white.withValues(alpha: 0.07),
                  width: 30,
                ),
              ),
            ),
          ),
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 7,
                ),
                decoration: BoxDecoration(
                  color: AppTheme.orange.withValues(alpha: 0.16),
                  borderRadius: BorderRadius.circular(30),
                ),
                child: const Text(
                  'PRONTO A PARTIRE?',
                  style: TextStyle(
                    color: AppTheme.orange,
                    fontSize: 11,
                    fontWeight: FontWeight.w700,
                    letterSpacing: 1.1,
                  ),
                ),
              ),
              const SizedBox(height: 20),
              Text(
                'Nuova gara',
                style: Theme.of(context).textTheme.headlineMedium?.copyWith(
                  color: Colors.white,
                  fontWeight: FontWeight.w700,
                ),
              ),
              const SizedBox(height: 8),
              ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 470),
                child: Text(
                  'Crea una nuova gara e prepara tutto per il giorno della corsa.',
                  style: Theme.of(context).textTheme.bodyLarge
                      ?.copyWith(color: Colors.white70, height: 1.5),
                ),
              ),
              const SizedBox(height: 24),
              Material(
                color: AppTheme.orange,
                borderRadius: BorderRadius.circular(12),
                child: InkWell(
                  onTap: onCreateRace,
                  borderRadius: BorderRadius.circular(12),
                  child: Padding(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 18,
                      vertical: 13,
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(
                          'Inizia',
                          style: Theme.of(context).textTheme.labelLarge
                              ?.copyWith(
                                color: Colors.white,
                                fontWeight: FontWeight.w700,
                              ),
                        ),
                        const SizedBox(width: 10),
                        const Icon(
                          Icons.arrow_forward_rounded,
                          color: Colors.white,
                          size: 19,
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _SectionsGrid extends StatelessWidget {
  const _SectionsGrid({
    required this.onOpenArchive,
    required this.onOpenAthletes,
    required this.onOpenCapturePairing,
    required this.onOpenCaptureCamera,
  });

  final VoidCallback? onOpenArchive;
  final VoidCallback? onOpenAthletes;
  final VoidCallback? onOpenCapturePairing;
  final VoidCallback? onOpenCaptureCamera;

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final width = constraints.maxWidth;
        final columns = width >= 900
            ? 3
            : width >= 600
            ? 2
            : 1;
        const spacing = 16.0;
        final cardWidth = (width - spacing * (columns - 1)) / columns;
        final cards = [
          _SectionCard(
            icon: Icons.groups_2_outlined,
            title: 'Gestione atleti',
            description: 'Consulta e organizza gli atleti.',
            onTap: onOpenAthletes,
          ),
          _SectionCard(
            icon: Icons.emoji_events_outlined,
            title: 'Archivio gare',
            description: 'Ritrova le gare passate.',
            onTap: onOpenArchive,
          ),
          const _SectionCard(
            icon: Icons.settings_outlined,
            title: 'Impostazioni',
            description: 'Personalizza la tua esperienza.',
          ),
          _SectionCard(
            icon: Icons.qr_code_2,
            title: 'Connessione dispositivi',
            description: 'Associa un dispositivo sulla rete Wi-Fi.',
            onTap: onOpenCapturePairing,
          ),
          if (onOpenCaptureCamera != null)
            _SectionCard(
              icon: Icons.camera_alt_outlined,
              title: 'Acquisizione immagini',
              description: 'Scatta e archivia fotografie.',
              onTap: onOpenCaptureCamera,
            ),
        ];
        final rows = <Widget>[];
        for (var start = 0; start < cards.length; start += columns) {
          final rowCards = cards.skip(start).take(columns).toList();
          rows.add(
            IntrinsicHeight(
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  for (var index = 0; index < rowCards.length; index++) ...[
                    SizedBox(width: cardWidth, child: rowCards[index]),
                    if (index < rowCards.length - 1)
                      const SizedBox(width: spacing),
                  ],
                ],
              ),
            ),
          );
        }

        return Column(
          children: [
            for (var index = 0; index < rows.length; index++) ...[
              if (index > 0) const SizedBox(height: spacing),
              rows[index],
            ],
          ],
        );
      },
    );
  }
}

class _SectionCard extends StatelessWidget {
  const _SectionCard({
    required this.icon,
    required this.title,
    required this.description,
    this.onTap,
  });

  final IconData icon;
  final String title;
  final String description;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: Colors.white,
      borderRadius: BorderRadius.circular(18),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(18),
        child: Container(
          padding: const EdgeInsets.all(20),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(18),
            border: Border.all(color: const Color(0xFFE9E9E6)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Icon(icon, color: AppTheme.orange, size: 27),
              const SizedBox(height: 16),
              Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    title,
                    style: Theme.of(context).textTheme.titleMedium?.copyWith(
                      color: AppTheme.charcoal,
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                  const SizedBox(height: 4),
                  Text(
                    description,
                    style: Theme.of(context).textTheme.bodySmall
                        ?.copyWith(color: Colors.black54),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}
