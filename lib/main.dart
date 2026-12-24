import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:sqflite/sqflite.dart';
import 'package:sqflite_common_ffi_web/sqflite_ffi_web.dart';

import 'app.dart';
import 'features/athletes/data/athlete_local_data_source.dart';
import 'features/athletes/data/sqlite_athlete_repository.dart';
import 'features/capture_media/data/capture_inbox_store.dart';
import 'features/capture_media/data/capture_outbox_store.dart';
import 'features/races/data/race_database.dart';
import 'features/races/data/race_local_data_source.dart';
import 'features/races/data/race_participation_local_data_source.dart';
import 'features/races/data/race_passage_local_data_source.dart';
import 'features/races/data/sqlite_race_participation_repository.dart';
import 'features/races/data/sqlite_race_passage_repository.dart';
import 'features/races/data/sqlite_race_repository.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  if (kIsWeb) {
    databaseFactory = databaseFactoryFfiWeb;
  }
  final database = await RaceDatabase().open();
  CaptureOutboxStore? captureOutbox;
  CaptureInboxStore? captureInbox;
  if (!kIsWeb) {
    captureOutbox = await CaptureOutboxStore.open(database: database);
    captureInbox = await CaptureInboxStore.open(database: database);
    for (final issue in captureInbox.startupRecovery.issues) {
      debugPrint('Recupero inbox immagini: $issue');
    }
    for (final issue in captureOutbox.startupRecovery.issues) {
      debugPrint(
        'Recupero fotografia ${issue.captureId.value} '
        '(${issue.failure.name}): ${issue.message}',
      );
    }
  }
  final repository = SqliteRaceRepository(RaceLocalDataSource(database));
  final athleteRepository = SqliteAthleteRepository(
    AthleteLocalDataSource(database),
  );
  final participationRepository = SqliteRaceParticipationRepository(
    RaceParticipationLocalDataSource(database),
  );
  final passageRepository = SqliteRacePassageRepository(
    RacePassageLocalDataSource(database),
  );
  runApp(
    GranVolpePlusApp(
      raceRepository: repository,
      athleteRepository: athleteRepository,
      participationRepository: participationRepository,
      passageRepository: passageRepository,
      captureOutboxStore: captureOutbox,
      captureInboxStore: captureInbox,
    ),
  );
}
