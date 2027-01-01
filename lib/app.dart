import 'package:material_ui/material_ui.dart';
import 'package:flutter/foundation.dart';

import 'features/athletes/domain/athlete_repository.dart';
import 'features/athletes/presentation/athlete_directory_screen.dart';
import 'features/capture_media/data/capture_inbox_store.dart';
import 'features/capture_media/data/capture_outbox_store.dart';
import 'features/capture_media/data/local_camera_capture_source.dart';
import 'features/capture_media/data/outbox_capture_archive.dart';
import 'features/capture_media/presentation/capture_camera_screen.dart';
import 'features/capture_connection/presentation/capture_pairing_screen.dart';
import 'features/camera_diagnostics/presentation/camera_diagnostics_screen.dart';
import 'features/home/presentation/home_screen.dart';
import 'features/races/domain/race_repository.dart';
import 'features/races/domain/race_participation_repository.dart';
import 'features/races/domain/race_passage_repository.dart';
import 'features/races/presentation/race_archive_screen.dart';
import 'features/races/presentation/race_configuration_screen.dart';
import 'theme/app_theme.dart';

class GranVolpePlusApp extends StatelessWidget {
  const GranVolpePlusApp({
    super.key,
    required this.raceRepository,
    required this.athleteRepository,
    required this.participationRepository,
    required this.passageRepository,
    this.captureOutboxStore,
    this.captureInboxStore,
  });

  final RaceRepository raceRepository;
  final AthleteRepository athleteRepository;
  final RaceParticipationRepository participationRepository;
  final RacePassageRepository passageRepository;
  final CaptureOutboxStore? captureOutboxStore;
  final CaptureInboxStore? captureInboxStore;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'GRAN VOLPE PLUS',
      theme: AppTheme.light,
      home: HomeScreen(
        onCreateRace: (context) {
          Navigator.of(context).push(
            MaterialPageRoute<void>(
              builder: (_) => RaceConfigurationScreen(
                repository: raceRepository,
                athleteRepository: athleteRepository,
                participationRepository: participationRepository,
                passageRepository: passageRepository,
              ),
            ),
          );
        },
        onOpenArchive: (context) {
          Navigator.of(context).push(
            MaterialPageRoute<void>(
              builder: (_) => RaceArchiveScreen(
                repository: raceRepository,
                athleteRepository: athleteRepository,
                participationRepository: participationRepository,
                passageRepository: passageRepository,
              ),
            ),
          );
        },
        onOpenAthletes: (context) {
          Navigator.of(context).push(
            MaterialPageRoute<void>(
              builder: (_) =>
                  AthleteDirectoryScreen(repository: athleteRepository),
            ),
          );
        },
        onOpenCapturePairing: (context) {
          Navigator.of(context).push(
            MaterialPageRoute<void>(
              builder: (_) => CapturePairingScreen(
                captureInboxStore: captureInboxStore,
                captureOutboxStore: captureOutboxStore,
              ),
            ),
          );
        },
        onOpenCaptureCamera: captureOutboxStore == null
            ? null
            : (context) {
                final store = captureOutboxStore!;
                Navigator.of(context).push(
                  MaterialPageRoute<void>(
                    builder: (_) => CaptureCameraScreen(
                      sourceFactory: (profile) async {
                        final deviceId = await store.getOrCreateDeviceId();
                        return LocalCameraCaptureSource(
                          deviceId: deviceId,
                          metadataFactory: store.createMetadataForFile,
                          photoProfile: profile,
                        );
                      },
                      archive: OutboxCaptureArchive(store: store),
                      photoFileLookup: store.originalFile,
                      photoProfileStore: store,
                    ),
                  ),
                );
              },
        onOpenCameraDiagnostics:
            kDebugMode ||
                (kProfileMode &&
                    const bool.fromEnvironment('CAMERA_DIAGNOSTICS_PROFILE'))
            ? (context) => Navigator.of(context).push(
                MaterialPageRoute<void>(
                  builder: (_) => const CameraDiagnosticsScreen(),
                ),
              )
            : null,
      ),
    );
  }
}
