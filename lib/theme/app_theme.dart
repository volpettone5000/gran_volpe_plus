import 'package:material_ui/material_ui.dart';

abstract final class AppTheme {
  static const orange = Color(0xFFF47721);
  static const charcoal = Color(0xFF25282B);
  static const background = Color(0xFFF7F7F5);

  static final light = ThemeData(
    useMaterial3: true,
    colorScheme: ColorScheme.fromSeed(
      seedColor: orange,
      brightness: Brightness.light,
      surface: Colors.white,
    ),
    scaffoldBackgroundColor: background,
    appBarTheme: const AppBarTheme(
      backgroundColor: background,
      foregroundColor: charcoal,
      surfaceTintColor: Colors.transparent,
    ),
  );
}
