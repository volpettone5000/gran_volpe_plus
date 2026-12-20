import 'package:material_ui/material_ui.dart';

import 'features/home/presentation/home_screen.dart';
import 'theme/app_theme.dart';

class GranVolpePlusApp extends StatelessWidget {
  const GranVolpePlusApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'GRAN VOLPE PLUS',
      theme: AppTheme.light,
      home: const HomeScreen(),
    );
  }
}
