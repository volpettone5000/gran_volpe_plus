import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:gran_volpe_plus/features/capture_media/application/capture_coordinator.dart';
import 'package:gran_volpe_plus/features/capture_media/data/local_camera_capture_source.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:gran_volpe_plus/features/capture_media/presentation/capture_camera_screen.dart';
import 'package:path/path.dart' as path;

void main() {
  late Directory temporaryDirectory;
  late File photoFile;

  setUp(() async {
    temporaryDirectory = await Directory.systemTemp.createTemp(
      'capture_camera_screen_',
    );
    photoFile = File(path.join(temporaryDirectory.path, 'saved.jpg'));
    await photoFile.writeAsBytes([1, 2, 3]);
  });

  tearDown(() async {
    await temporaryDirectory.delete(recursive: true);
  });

  testWidgets('requests camera permission, captures and previews saved photo', (
    tester,
  ) async {
    final permission = _FakePermissionGateway(
      status: CameraPermissionAccess.denied,
      requestResult: CameraPermissionAccess.granted,
    );
    final source = _FakePreviewableSource(_photo());
    final archive = _FakeCaptureArchive();
    await tester.pumpWidget(
      MaterialApp(
        home: CaptureCameraScreen(
          sourceFactory: (_) async => source,
          archive: archive,
          photoFileLookup: (_) async => photoFile,
          permissionGateway: permission,
        ),
      ),
    );
    await tester.pumpAndSettle();

    expect(permission.requestCount, 1);
    expect(source.startCount, 1);
    expect(find.text('camera-preview'), findsOneWidget);

    await tester.ensureVisible(find.text('Scatta fotografia'));
    await tester.tap(find.text('Scatta fotografia'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    expect(archive.photos, hasLength(1));
    expect(find.text('Fotografia salvata'), findsOneWidget);
    expect(find.byType(Image), findsOneWidget);
    expect(source.stopCount, 1);

    await tester.tap(find.text('Torna alla fotocamera'));
    await tester.pumpAndSettle();
    expect(find.text('camera-preview'), findsOneWidget);
    expect(source.startCount, 2);
  });

  testWidgets('shows settings action for a permanently denied permission', (
    tester,
  ) async {
    final permission = _FakePermissionGateway(
      status: CameraPermissionAccess.permanentlyDenied,
    );
    await tester.pumpWidget(
      MaterialApp(
        home: CaptureCameraScreen(
          sourceFactory: (_) async => _FakePreviewableSource(_photo()),
          archive: _FakeCaptureArchive(),
          photoFileLookup: (_) async => photoFile,
          permissionGateway: permission,
        ),
      ),
    );
    await tester.pumpAndSettle();

    expect(
      find.text(
        'Permesso fotocamera negato. Abilitalo dalle impostazioni dell’app.',
      ),
      findsNWidgets(2),
    );
    await tester.tap(find.text('Apri impostazioni'));
    await tester.pumpAndSettle();
    expect(permission.settingsOpened, isTrue);
  });

  testWidgets('selects and persists camera profile before source creation', (
    tester,
  ) async {
    final permission = _FakePermissionGateway(
      status: CameraPermissionAccess.granted,
    );
    final preferences = _FakePhotoProfileStore();
    final source = _FakePreviewableSource(_photo());
    final requestedProfiles = <CapturePhotoProfile>[];
    await tester.pumpWidget(
      MaterialApp(
        home: CaptureCameraScreen(
          sourceFactory: (profile) async {
            requestedProfiles.add(profile);
            return source;
          },
          archive: _FakeCaptureArchive(),
          photoFileLookup: (_) async => photoFile,
          permissionGateway: permission,
          photoProfileStore: preferences,
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(requestedProfiles, [CapturePhotoProfile.standard]);

    await tester.tap(find.byKey(const ValueKey('capture-photo-profile')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Economica').last);
    await tester.pumpAndSettle();

    expect(await preferences.readPhotoProfile(), CapturePhotoProfile.economy);
    expect(requestedProfiles, [
      CapturePhotoProfile.standard,
      CapturePhotoProfile.economy,
    ]);
  });

  testWidgets('rechecks revoked permission when returning to the app', (
    tester,
  ) async {
    final permission = _FakePermissionGateway(
      status: CameraPermissionAccess.granted,
      requestResult: CameraPermissionAccess.granted,
    );
    final source = _FakePreviewableSource(_photo());
    await tester.pumpWidget(
      MaterialApp(
        home: CaptureCameraScreen(
          sourceFactory: (_) async => source,
          archive: _FakeCaptureArchive(),
          photoFileLookup: (_) async => photoFile,
          permissionGateway: permission,
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(source.startCount, 1);

    permission.setStatus(CameraPermissionAccess.denied);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();

    expect(source.stopCount, 1);
    expect(find.text('Consenti fotocamera'), findsOneWidget);
    expect(source.startCount, 1);
  });

  testWidgets('handles inactive, paused, detached and resumed transitions', (
    tester,
  ) async {
    final permission = _FakePermissionGateway(
      status: CameraPermissionAccess.granted,
    );
    final source = _FakePreviewableSource(_photo());
    await tester.pumpWidget(
      MaterialApp(
        home: CaptureCameraScreen(
          sourceFactory: (_) async => source,
          archive: _FakeCaptureArchive(),
          photoFileLookup: (_) async => photoFile,
          permissionGateway: permission,
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(source.startCount, 1);

    for (final state in [
      AppLifecycleState.inactive,
      AppLifecycleState.paused,
      AppLifecycleState.detached,
    ]) {
      tester.binding.handleAppLifecycleStateChanged(state);
      await tester.pump();
    }
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();

    expect(source.stopCount, 3);
    expect(source.startCount, 2);
    expect(find.text('camera-preview'), findsOneWidget);
  });

  testWidgets('keeps the photo available to retry after storage failure', (
    tester,
  ) async {
    final permission = _FakePermissionGateway(
      status: CameraPermissionAccess.granted,
    );
    final source = _FakePreviewableSource(_photo(file: photoFile));
    final archive = _FakeCaptureArchive()..fail = true;
    await tester.pumpWidget(
      MaterialApp(
        home: CaptureCameraScreen(
          sourceFactory: (_) async => source,
          archive: archive,
          photoFileLookup: (_) async => photoFile,
          permissionGateway: permission,
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('Scatta fotografia'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    expect(
      find.text('Fotografia acquisita, salvataggio non riuscito'),
      findsOneWidget,
    );
    expect(find.text('Riprova salvataggio'), findsOneWidget);
    expect(find.byType(Image), findsOneWidget);

    archive.fail = false;
    await tester.tap(find.text('Riprova salvataggio'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    expect(find.text('Fotografia salvata'), findsOneWidget);
    expect(archive.photos, hasLength(2));
  });
}

CapturedPhoto _photo({File? file}) {
  final payload = Uint8List.fromList([1, 2, 3]);
  return CapturedPhoto(
    metadata: CaptureMetadata(
      captureId: CaptureId('screen-photo'),
      deviceId: CaptureDeviceId('screen-device'),
      sequence: 1,
      capturedAt: DateTime.utc(2026, 12, 22),
      byteLength: payload.length,
      mimeType: 'image/jpeg',
      sha256:
          '039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81',
    ),
    payload: file == null
        ? _MemoryPayload(payload)
        : FileCapturePayload(file: file, byteLength: payload.length),
  );
}

class _MemoryPayload implements CapturePayload {
  _MemoryPayload(this._bytes);

  final Uint8List _bytes;

  @override
  int get byteLength => _bytes.length;

  @override
  Stream<List<int>> openRead() => Stream.value(_bytes);
}

class _FakeCaptureArchive implements CaptureArchive {
  final photos = <CapturedPhoto>[];
  bool fail = false;

  @override
  Future<CaptureOutboxEntry> save(CapturedPhoto photo) async {
    photos.add(photo);
    if (fail) {
      throw const CaptureStorageException(
        CaptureStorageFailure.insufficientSpace,
        'not enough storage',
      );
    }
    return CaptureOutboxEntry(
      captureId: photo.metadata.captureId,
      deviceId: photo.metadata.deviceId,
      sequence: photo.metadata.sequence,
      capturedAt: photo.metadata.capturedAt,
      byteLength: photo.metadata.byteLength,
      mimeType: photo.metadata.mimeType,
      sha256: photo.metadata.sha256,
      status: CaptureOutboxStatus.queued,
      relativePath: 'outbox/${photo.metadata.captureId.value}.image',
    );
  }
}

class _FakePhotoProfileStore implements CapturePhotoProfileStore {
  CapturePhotoProfile profile = CapturePhotoProfile.standard;

  @override
  Future<CapturePhotoProfile> readPhotoProfile() async => profile;

  @override
  Future<void> writePhotoProfile(CapturePhotoProfile value) async {
    profile = value;
  }
}

class _FakePermissionGateway implements CameraPermissionGateway {
  _FakePermissionGateway({
    required CameraPermissionAccess status,
    this.requestResult,
  }) : _status = status,
       _requestFallback = status;

  final CameraPermissionAccess? requestResult;
  final CameraPermissionAccess _requestFallback;
  CameraPermissionAccess _status;
  int requestCount = 0;
  bool settingsOpened = false;

  @override
  Future<CameraPermissionAccess> status() async => _status;

  @override
  Future<CameraPermissionAccess> request() async {
    requestCount++;
    _status = requestResult ?? _requestFallback;
    return _status;
  }

  @override
  Future<bool> openAppSettings() async {
    settingsOpened = true;
    return true;
  }

  void setStatus(CameraPermissionAccess status) => _status = status;
}

class _FakePreviewableSource implements PreviewableCaptureSource {
  _FakePreviewableSource(this.photo);

  final CapturedPhoto photo;
  int startCount = 0;
  int stopCount = 0;

  @override
  CaptureDeviceId get deviceId => photo.metadata.deviceId;

  @override
  Stream<CaptureFrame> get analysisFrames => const Stream.empty();

  @override
  Widget buildPreview() => const Center(child: Text('camera-preview'));

  @override
  Future<void> start() async {
    startCount++;
  }

  @override
  Stream<CapturedPhoto> capture(CaptureRequest request) async* {
    expect(request.trigger, CaptureTriggerKind.manual);
    yield photo;
  }

  @override
  Future<void> stop() async {
    stopCount++;
  }
}
