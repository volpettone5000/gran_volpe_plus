import 'package:material_ui/material_ui.dart';

import 'features/home/presentation/home_screen.dart';
import 'features/races/domain/race_repository.dart';
import 'features/races/presentation/race_archive_screen.dart';
import 'features/races/presentation/race_configuration_screen.dart';
import 'theme/app_theme.dart';

class GranVolpePlusApp extends StatelessWidget {
  const GranVolpePlusApp({super.key, required this.raceRepository});

  final RaceRepository raceRepository;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'GRAN VOLPE PLUS',
      theme: AppTheme.light,
      home: HomeScreen(
        onCreateRace: (context) {
          Navigator.of(context).push(
            MaterialPageRoute<void>(
              builder: (_) =>
                  RaceConfigurationScreen(repository: raceRepository),
            ),
          );
        },
        onOpenArchive: (context) {
          Navigator.of(context).push(
            MaterialPageRoute<void>(
              builder: (_) => RaceArchiveScreen(repository: raceRepository),
            ),
          );
        },
      ),
    );
  }
}
