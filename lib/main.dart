import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:sqflite/sqflite.dart';
import 'package:sqflite_common_ffi_web/sqflite_ffi_web.dart';

import 'app.dart';
import 'features/races/data/race_database.dart';
import 'features/races/data/race_local_data_source.dart';
import 'features/races/data/sqlite_race_repository.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  if (kIsWeb) {
    databaseFactory = databaseFactoryFfiWeb;
  }
  final database = await RaceDatabase().open();
  final repository = SqliteRaceRepository(RaceLocalDataSource(database));
  runApp(GranVolpePlusApp(raceRepository: repository));
}
