import 'dart:async';
import 'dart:io';

import 'package:camera/camera.dart';
import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:permission_handler/permission_handler.dart' as permissions;

import '../../capture_connection/application/capture_image_transfer_client.dart';
import '../application/capture_coordinator.dart';
import '../application/capture_performance_diagnostics.dart';
import '../data/local_camera_capture_source.dart';
import '../domain/capture_contracts.dart';

enum CameraPermissionAccess { granted, denied, permanentlyDenied, restricted }

abstract interface class CameraPermissionGateway {
  Future<CameraPermissionAccess> status();

  Future<CameraPermissionAccess> request();

  Future<bool> openAppSettings();
}

class PermissionHandlerCameraPermissionGateway
    implements CameraPermissionGateway {
  const PermissionHandlerCameraPermissionGateway();

  @override
  Future<CameraPermissionAccess> status() async =>
      _mapPermissionStatus(await permissions.Permission.camera.status);

  @override
  Future<CameraPermissionAccess> request() async =>
      _mapPermissionStatus(await permissions.Permission.camera.request());

  @override
  Future<bool> openAppSettings() => permissions.openAppSettings();

  CameraPermissionAccess _mapPermissionStatus(
    permissions.PermissionStatus status,
  ) {
    if (status.isGranted) return CameraPermissionAccess.granted;
    if (status.isPermanentlyDenied) {
      return CameraPermissionAccess.permanentlyDenied;
    }
    if (status.isRestricted) return CameraPermissionAccess.restricted;
    return CameraPermissionAccess.denied;
  }
}

typedef PreviewableCaptureSourceFactory =
    Future<PreviewableCaptureSource> Function(CapturePhotoProfile profile);
typedef CapturePhotoFileLookup = Future<File?> Function(CaptureId captureId);

class CaptureCameraScreen extends StatefulWidget {
  const CaptureCameraScreen({
    required this.sourceFactory,
    required this.archive,
    required this.photoFileLookup,
    this.transferClient,
    this.photoProfileStore,
    this.permissionGateway = const PermissionHandlerCameraPermissionGateway(),
    super.key,
  });

  final PreviewableCaptureSourceFactory sourceFactory;
  final CaptureArchive archive;
  final CapturePhotoFileLookup photoFileLookup;
  final CaptureImageTransferClient? transferClient;
  final CapturePhotoProfileStore? photoProfileStore;
  final CameraPermissionGateway permissionGateway;

  @override
  State<CaptureCameraScreen> createState() => _CaptureCameraScreenState();
}

class _CaptureCameraScreenState extends State<CaptureCameraScreen>
    with WidgetsBindingObserver {
  PreviewableCaptureSource? _source;
  CaptureCoordinator? _coordinator;
  CameraPermissionAccess? _permissionAccess;
  File? _capturedFile;
  CaptureId? _capturedId;
  CapturedPhoto? _pendingPhoto;
  String _status = 'Preparazione fotocamera…';
  String? _errorMessage;
  bool _cameraReady = false;
  bool _initializing = false;
  bool _resumeAfterInitialization = false;
  bool _capturing = false;
  bool _lifecycleActive = true;
  bool _transferBusy = false;
  bool _transferSucceeded = false;
  String? _transferStatus;
  CaptureTransferCancellation? _transferCancellation;
  int _lifecycleGeneration = 0;
  bool _previewDiagnosticRecorded = false;
  CapturePhotoProfile _photoProfile = CapturePhotoProfile.standard;
  CapturePhotoProfile? _sourceProfile;
  bool _photoProfileLoaded = false;
  final CapturePerformanceDiagnostics _diagnostics =
      CapturePerformanceDiagnostics.instance;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (!kIsWeb) {
      unawaited(_loadPhotoProfileAndInitialize());
    }
  }

  Future<void> _loadPhotoProfileAndInitialize() async {
    final store = widget.photoProfileStore;
    if (store != null) {
      try {
        _photoProfile = await store.readPhotoProfile();
      } on Object catch (error) {
        debugPrint('Lettura profilo fotografico non riuscita: $error');
      }
    }
    _photoProfileLoaded = true;
    _diagnostics.setPhotoProfile(_photoProfile);
    if (mounted && _lifecycleActive) {
      await _initializeCamera(requestPermission: true);
    }
  }

  Future<void> _selectPhotoProfile(CapturePhotoProfile? profile) async {
    if (profile == null ||
        profile == _photoProfile ||
        _capturing ||
        _initializing) {
      return;
    }
    final oldSource = _source;
    try {
      await widget.photoProfileStore?.writePhotoProfile(profile);
      if (!mounted) return;
      setState(() {
        _photoProfile = profile;
        _cameraReady = false;
        _status = 'Applicazione profilo fotografico…';
      });
      _diagnostics.setPhotoProfile(profile);
      if (oldSource != null) await _stopSource(oldSource);
      if (!mounted) return;
      _source = null;
      _sourceProfile = null;
      _coordinator = null;
      if (_lifecycleActive) {
        await _initializeCamera(requestPermission: false);
      }
    } on Object catch (error) {
      if (mounted) {
        setState(() {
          _cameraReady = false;
          _errorMessage = 'Profilo fotografico non applicato: $error';
        });
      }
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _lifecycleActive = true;
      if (!kIsWeb && _photoProfileLoaded) {
        unawaited(_initializeCamera(requestPermission: false));
      }
      return;
    }
    if (state == AppLifecycleState.inactive ||
        state == AppLifecycleState.paused ||
        state == AppLifecycleState.detached) {
      _lifecycleActive = false;
      _lifecycleGeneration++;
      _resumeAfterInitialization = false;
      if (mounted) {
        setState(() {
          _cameraReady = false;
          _status = 'Fotocamera in pausa';
        });
      }
      final source = _source;
      if (source != null) unawaited(_stopSource(source));
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _transferCancellation?.cancel();
    final source = _source;
    if (source != null) unawaited(_stopSource(source));
    super.dispose();
  }

  Future<void> _initializeCamera({required bool requestPermission}) async {
    if (_initializing) {
      _resumeAfterInitialization = true;
      return;
    }
    final generation = ++_lifecycleGeneration;
    _initializing = true;
    if (mounted) {
      setState(() {
        _status = 'Verifica del permesso fotocamera…';
        _errorMessage = null;
      });
    }

    try {
      var access = await widget.permissionGateway.status();
      if (access == CameraPermissionAccess.denied && requestPermission) {
        access = await widget.permissionGateway.request();
      }
      if (!_isCurrent(generation)) return;
      _permissionAccess = access;
      if (access != CameraPermissionAccess.granted) {
        setState(() {
          _cameraReady = false;
          _status = _permissionMessage(access);
        });
        return;
      }

      if (_source != null && _sourceProfile != _photoProfile) {
        await _stopSource(_source!);
        _source = null;
        _coordinator = null;
      }
      final source = _source ??= await widget.sourceFactory(_photoProfile);
      _sourceProfile = _photoProfile;
      if (!_isCurrent(generation)) return;
      await source.start();
      if (!_isCurrent(generation)) {
        await source.stop();
        return;
      }
      _coordinator ??= CaptureCoordinator(
        source: source,
        archive: widget.archive,
      );
      setState(() {
        _cameraReady = true;
        _status = 'Fotocamera pronta';
        _errorMessage = null;
      });
    } on CameraException catch (error) {
      if (_isCurrent(generation)) {
        setState(() {
          _cameraReady = false;
          _status = 'Fotocamera non disponibile';
          _errorMessage = _cameraErrorMessage(error);
        });
      }
    } on Object catch (error) {
      if (_isCurrent(generation)) {
        setState(() {
          _cameraReady = false;
          _status = 'Fotocamera non disponibile';
          _errorMessage = error.toString();
        });
      }
    } finally {
      _initializing = false;
      if (mounted) setState(() {});
      if (_resumeAfterInitialization && _lifecycleActive && mounted) {
        _resumeAfterInitialization = false;
        unawaited(_initializeCamera(requestPermission: false));
      }
    }
  }

  bool _isCurrent(int generation) =>
      mounted && _lifecycleActive && generation == _lifecycleGeneration;

  Future<void> _stopSource(PreviewableCaptureSource source) async {
    try {
      await source.stop();
    } on Object catch (error) {
      debugPrint('Rilascio fotocamera non riuscito: $error');
    }
  }

  Future<void> _takePhoto() async {
    if (!_cameraReady || _capturing) return;
    _diagnostics.beginCapture();
    _previewDiagnosticRecorded = false;
    setState(() {
      _capturing = true;
      _status = 'Acquisizione e salvataggio…';
      _errorMessage = null;
    });
    try {
      final entries = await _coordinator!.capture(const ManualCaptureTrigger());
      final entry = entries.last;
      final file = await widget.photoFileLookup(entry.captureId);
      if (file == null) {
        throw StateError('La fotografia salvata non è disponibile.');
      }
      final source = _source;
      if (source != null) await _stopSource(source);
      if (!mounted) return;
      setState(() {
        _cameraReady = false;
        _capturedFile = file;
        _capturedId = entry.captureId;
        _transferSucceeded = false;
        _transferStatus = null;
        _pendingPhoto = null;
        _status = 'Fotografia salvata';
      });
    } on CaptureArchiveException catch (error) {
      final source = _source;
      if (source != null) await _stopSource(source);
      if (!mounted) return;
      final payload = error.photo.payload;
      setState(() {
        _cameraReady = false;
        _pendingPhoto = error.photo;
        _capturedFile = payload is FileCapturePayload ? payload.file : null;
        _status = 'Fotografia acquisita, salvataggio non riuscito';
        _errorMessage = _captureErrorMessage(error.cause);
      });
    } on Object catch (error) {
      if (!mounted) return;
      setState(() {
        _status = 'Scatto non riuscito';
        _errorMessage = _captureErrorMessage(error);
      });
    } finally {
      if (mounted) setState(() => _capturing = false);
    }
  }

  Future<void> _retryArchive() async {
    final photo = _pendingPhoto;
    if (photo == null || _capturing) return;
    setState(() {
      _capturing = true;
      _status = 'Nuovo tentativo di salvataggio…';
      _errorMessage = null;
    });
    try {
      final entry = await _coordinator!.savePhoto(photo);
      final file = await widget.photoFileLookup(entry.captureId);
      if (file == null) {
        throw StateError('La fotografia salvata non è disponibile.');
      }
      if (!mounted) return;
      setState(() {
        _pendingPhoto = null;
        _capturedFile = file;
        _capturedId = entry.captureId;
        _transferSucceeded = false;
        _transferStatus = null;
        _status = 'Fotografia salvata';
      });
    } on Object catch (error) {
      if (!mounted) return;
      setState(() {
        _status = 'Salvataggio non riuscito';
        _errorMessage = _captureErrorMessage(error);
      });
    } finally {
      if (mounted) setState(() => _capturing = false);
    }
  }

  Future<void> _openSettings() async {
    final opened = await widget.permissionGateway.openAppSettings();
    if (!opened && mounted) {
      setState(() {
        _errorMessage = 'Impossibile aprire le impostazioni dell’app.';
      });
    }
  }

  Future<void> _sendCapturedPhoto() async {
    final transfer = widget.transferClient;
    final captureId = _capturedId;
    if (transfer == null || captureId == null || _transferBusy) return;
    final cancellation = CaptureTransferCancellation();
    setState(() {
      _transferBusy = true;
      _transferCancellation = cancellation;
      _transferStatus = 'Preparazione del trasferimento';
      _errorMessage = null;
    });
    try {
      final result = await transfer.send(
        captureId,
        photoProfile: _photoProfile,
        cancellation: cancellation,
        onStatus: (status) {
          if (mounted) setState(() => _transferStatus = status);
        },
      );
      if (!mounted) return;
      setState(() {
        _transferSucceeded = true;
        _capturedFile = null;
        _transferStatus = result.createdOnHost
            ? 'Fotografia ricevuta e archiviata sull’host.'
            : 'Fotografia già presente sull’host; ricevuta confermata.';
      });
    } on CaptureImageTransferCancelled {
      if (mounted) {
        setState(() {
          _transferStatus = 'Trasferimento annullato; originale conservato.';
        });
      }
    } on CaptureImageTransferException catch (error) {
      if (mounted) {
        setState(() {
          _transferStatus = 'Trasferimento non completato.';
          _errorMessage = error.message;
        });
      }
    } on Object catch (error) {
      if (mounted) {
        setState(() {
          _transferStatus = 'Trasferimento non completato.';
          _errorMessage = error.toString();
        });
      }
    } finally {
      if (mounted) {
        setState(() {
          _transferBusy = false;
          _transferCancellation = null;
        });
      }
    }
  }

  Future<void> _returnToCamera() async {
    final resumeWatch = Stopwatch()..start();
    if (!_cameraReady) {
      await _initializeCamera(requestPermission: false);
    }
    if (mounted && _cameraReady) {
      _diagnostics.record('next_capture_available_ms', resumeWatch.elapsed);
      setState(() {
        _capturedFile = null;
        _capturedId = null;
        _transferSucceeded = false;
        _transferStatus = null;
        _status = 'Fotocamera pronta';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    if (kIsWeb) {
      return Scaffold(
        appBar: AppBar(title: const Text('Acquisizione immagini')),
        body: const Center(
          child: Padding(
            padding: EdgeInsets.all(24),
            child: Text(
              'L’acquisizione tramite fotocamera nativa non è supportata sul Web.',
              textAlign: TextAlign.center,
            ),
          ),
        ),
      );
    }

    return Scaffold(
      appBar: AppBar(title: const Text('Acquisizione immagini')),
      body: SafeArea(
        child: LayoutBuilder(
          builder: (context, constraints) => SingleChildScrollView(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(
                  _status,
                  style: Theme.of(context).textTheme.titleMedium,
                  textAlign: TextAlign.center,
                ),
                if (_errorMessage != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    _errorMessage!,
                    style: TextStyle(
                      color: Theme.of(context).colorScheme.error,
                    ),
                    textAlign: TextAlign.center,
                  ),
                ],
                const CapturePerformancePanel(),
                const SizedBox(height: 16),
                if (_transferSucceeded)
                  _buildTransferComplete()
                else if (_capturedFile case final file?)
                  _buildCapturedPhoto(
                    file,
                    maximumHeight: constraints.maxHeight * 0.55,
                  )
                else if (_pendingPhoto != null)
                  _buildUnarchivedPhoto(
                    maximumHeight: constraints.maxHeight * 0.55,
                  )
                else if (_cameraReady)
                  _buildLivePreview(maximumHeight: constraints.maxHeight * 0.55)
                else
                  _buildPermissionOrLoadingState(),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildLivePreview({required double maximumHeight}) {
    final source = _source!;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        DropdownButtonFormField<CapturePhotoProfile>(
          key: const ValueKey('capture-photo-profile'),
          initialValue: _photoProfile,
          decoration: const InputDecoration(
            labelText: 'Profilo fotografico',
            isDense: true,
          ),
          items: [
            for (final profile in CapturePhotoProfile.values)
              DropdownMenuItem(value: profile, child: Text(profile.label)),
          ],
          onChanged: _capturing || _initializing ? null : _selectPhotoProfile,
        ),
        const SizedBox(height: 8),
        ClipRRect(
          borderRadius: BorderRadius.circular(16),
          child: ConstrainedBox(
            constraints: BoxConstraints(
              minHeight: 220,
              maxHeight: maximumHeight.clamp(220, 480),
            ),
            child: Center(child: source.buildPreview()),
          ),
        ),
        const SizedBox(height: 20),
        FilledButton.icon(
          onPressed: _capturing ? null : _takePhoto,
          icon: _capturing
              ? const SizedBox.square(
                  dimension: 20,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              : const Icon(Icons.camera_alt),
          label: Text(_capturing ? 'Salvataggio…' : 'Scatta fotografia'),
          style: FilledButton.styleFrom(
            minimumSize: const Size.fromHeight(56),
            backgroundColor: const Color(0xFFE56B24),
          ),
        ),
      ],
    );
  }

  Widget _buildCapturedPhoto(File file, {required double maximumHeight}) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        ClipRRect(
          borderRadius: BorderRadius.circular(16),
          child: SizedBox(
            height: maximumHeight.clamp(220, 480),
            child: Image.file(
              file,
              fit: BoxFit.contain,
              cacheWidth:
                  (MediaQuery.sizeOf(context).width *
                          MediaQuery.devicePixelRatioOf(context))
                      .round(),
              cacheHeight:
                  (maximumHeight.clamp(220, 480) *
                          MediaQuery.devicePixelRatioOf(context))
                      .round(),
              filterQuality: FilterQuality.medium,
              frameBuilder: (context, child, frame, wasSynchronouslyLoaded) {
                if (!_previewDiagnosticRecorded &&
                    (frame != null || wasSynchronouslyLoaded)) {
                  _previewDiagnosticRecorded = true;
                  _diagnostics.recordSinceCapture('preview_available_ms');
                }
                return child;
              },
              errorBuilder: (context, error, stackTrace) => const Center(
                child: Text('Anteprima della fotografia non disponibile.'),
              ),
            ),
          ),
        ),
        const SizedBox(height: 16),
        if (_pendingPhoto != null) ...[
          FilledButton.icon(
            onPressed: _capturing ? null : _retryArchive,
            icon: const Icon(Icons.save_outlined),
            label: Text(_capturing ? 'Salvataggio…' : 'Riprova salvataggio'),
          ),
          const SizedBox(height: 8),
        ],
        if (_pendingPhoto == null)
          if (widget.transferClient != null && _capturedId != null) ...[
            if (_transferStatus != null) ...[
              const SizedBox(height: 8),
              Text(_transferStatus!, textAlign: TextAlign.center),
            ],
            const SizedBox(height: 10),
            if (_transferBusy)
              OutlinedButton.icon(
                onPressed: () => _transferCancellation?.cancel(),
                icon: const Icon(Icons.cancel_outlined),
                label: const Text('Annulla invio'),
              )
            else
              FilledButton.icon(
                onPressed: _sendCapturedPhoto,
                icon: const Icon(Icons.upload),
                label: const Text('Invia fotografia all’host'),
              ),
            const SizedBox(height: 8),
          ],
        if (_pendingPhoto == null)
          if (_permissionAccess == CameraPermissionAccess.permanentlyDenied)
            FilledButton(
              onPressed: _openSettings,
              child: const Text('Apri impostazioni'),
            )
          else if (_permissionAccess == CameraPermissionAccess.denied)
            FilledButton(
              onPressed: () => _initializeCamera(requestPermission: true),
              child: const Text('Consenti fotocamera'),
            )
          else
            FilledButton.icon(
              onPressed: _returnToCamera,
              icon: const Icon(Icons.camera_alt),
              label: const Text('Torna alla fotocamera'),
            ),
      ],
    );
  }

  Widget _buildTransferComplete() => Column(
    children: [
      const SizedBox(height: 36),
      const Icon(Icons.cloud_done_outlined, size: 64),
      const SizedBox(height: 16),
      Text(_transferStatus ?? 'Fotografia ricevuta dall’host.'),
      const SizedBox(height: 16),
      OutlinedButton.icon(
        onPressed: _capturing ? null : _returnToCamera,
        icon: const Icon(Icons.camera_alt),
        label: const Text('Scatta un’altra fotografia'),
      ),
    ],
  );

  Widget _buildUnarchivedPhoto({required double maximumHeight}) => Column(
    children: [
      SizedBox(
        height: maximumHeight.clamp(220, 480),
        child: Center(
          child: Text(
            'Anteprima non disponibile per questo formato di sorgente.',
            textAlign: TextAlign.center,
          ),
        ),
      ),
      FilledButton.icon(
        onPressed: _capturing ? null : _retryArchive,
        icon: const Icon(Icons.save_outlined),
        label: Text(_capturing ? 'Salvataggio…' : 'Riprova salvataggio'),
      ),
    ],
  );

  Widget _buildPermissionOrLoadingState() {
    final access = _permissionAccess;
    if (access == null) {
      return const Padding(
        padding: EdgeInsets.all(32),
        child: Center(child: CircularProgressIndicator()),
      );
    }
    if (access == CameraPermissionAccess.granted && _errorMessage != null) {
      return Column(
        children: [
          const Icon(Icons.error_outline, size: 52),
          const SizedBox(height: 12),
          Text(_errorMessage!, textAlign: TextAlign.center),
          const SizedBox(height: 12),
          FilledButton(
            onPressed: () => _initializeCamera(requestPermission: false),
            child: const Text('Riprova'),
          ),
        ],
      );
    }
    if (access == CameraPermissionAccess.permanentlyDenied ||
        access == CameraPermissionAccess.restricted) {
      return Column(
        children: [
          const Icon(Icons.no_photography_outlined, size: 52),
          const SizedBox(height: 12),
          Text(_permissionMessage(access), textAlign: TextAlign.center),
          if (access == CameraPermissionAccess.permanentlyDenied) ...[
            const SizedBox(height: 12),
            FilledButton(
              onPressed: _openSettings,
              child: const Text('Apri impostazioni'),
            ),
          ],
        ],
      );
    }
    if (access == CameraPermissionAccess.denied) {
      return Column(
        children: [
          const Icon(Icons.no_photography_outlined, size: 52),
          const SizedBox(height: 12),
          Text(_permissionMessage(access), textAlign: TextAlign.center),
          const SizedBox(height: 12),
          FilledButton(
            onPressed: () => _initializeCamera(requestPermission: true),
            child: const Text('Consenti fotocamera'),
          ),
        ],
      );
    }
    return const Padding(
      padding: EdgeInsets.all(32),
      child: Center(child: CircularProgressIndicator()),
    );
  }

  String _permissionMessage(CameraPermissionAccess access) => switch (access) {
    CameraPermissionAccess.granted => 'Permesso fotocamera concesso.',
    CameraPermissionAccess.denied =>
      'Il permesso fotocamera è necessario per scattare.',
    CameraPermissionAccess.permanentlyDenied =>
      'Permesso fotocamera negato. Abilitalo dalle impostazioni dell’app.',
    CameraPermissionAccess.restricted =>
      'L’accesso alla fotocamera è limitato dal dispositivo.',
  };

  String _cameraErrorMessage(CameraException error) {
    if (error.code.startsWith('CameraAccessDenied')) {
      return 'Accesso alla fotocamera negato. Verifica il permesso dell’app.';
    }
    return '${error.code}: ${error.description ?? 'Errore fotocamera.'}';
  }

  String _captureErrorMessage(Object error) {
    if (error is CaptureStorageException) {
      return switch (error.failure) {
        CaptureStorageFailure.insufficientSpace =>
          'Spazio insufficiente per salvare la fotografia.',
        CaptureStorageFailure.quotaExceeded =>
          'La quota di spazio per le fotografie è esaurita.',
        CaptureStorageFailure.photoTooLarge =>
          'La fotografia supera la dimensione massima consentita.',
        _ => error.message,
      };
    }
    if (error is CameraException) return _cameraErrorMessage(error);
    return error.toString();
  }
}
