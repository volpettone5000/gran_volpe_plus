import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';

import '../domain/capture_contracts.dart';

class CapturePerformanceDiagnostics extends ChangeNotifier {
  CapturePerformanceDiagnostics._();

  static final CapturePerformanceDiagnostics instance =
      CapturePerformanceDiagnostics._();

  final Map<String, int> _microseconds = {};
  final Map<String, int> _counts = {};
  final Map<String, Stopwatch> _marks = {};
  Stopwatch? _captureClock;
  int? _photoBytes;
  int? _photoWidth;
  int? _photoHeight;
  CapturePhotoProfile? _photoProfile;

  bool get enabled => kDebugMode || kProfileMode;
  Map<String, int> get milliseconds => Map.unmodifiable({
    for (final entry in _microseconds.entries)
      entry.key: (entry.value / 1000).round(),
  });
  Map<String, int> get counts => Map.unmodifiable(_counts);
  int? get photoBytes => _photoBytes;
  int? get photoWidth => _photoWidth;
  int? get photoHeight => _photoHeight;
  CapturePhotoProfile? get photoProfile => _photoProfile;

  void beginCapture() {
    _microseconds.clear();
    _counts.clear();
    _marks.clear();
    _photoBytes = null;
    _photoWidth = null;
    _photoHeight = null;
    _captureClock = Stopwatch()..start();
    notifyListeners();
  }

  void beginHostReceive() {
    _microseconds.clear();
    _counts.clear();
    _marks.clear();
    _photoBytes = null;
    _photoWidth = null;
    _photoHeight = null;
    _photoProfile = null;
    _marks['host_receive_started'] = Stopwatch()..start();
    notifyListeners();
  }

  void mark(String name) {
    if (!enabled) return;
    _marks[name] = Stopwatch()..start();
  }

  void recordSinceMark(String key, String markName) {
    final mark = _marks[markName];
    if (mark != null) record(key, mark.elapsed);
  }

  void recordSinceCapture(String key) {
    final clock = _captureClock;
    if (clock != null) record(key, clock.elapsed);
  }

  void record(String key, Duration elapsed, {bool accumulate = false}) {
    if (!enabled) return;
    final value = elapsed.inMicroseconds;
    _microseconds[key] = accumulate ? (_microseconds[key] ?? 0) + value : value;
    notifyListeners();
  }

  void recordPhoto({required int bytes, int? width, int? height}) {
    if (!enabled) return;
    _photoBytes = bytes;
    _photoWidth = width;
    _photoHeight = height;
    notifyListeners();
  }

  void setPhotoProfile(CapturePhotoProfile profile) {
    if (!enabled) return;
    _photoProfile = profile;
    notifyListeners();
  }

  void count(String key, [int amount = 1]) {
    if (!enabled) return;
    _counts[key] = (_counts[key] ?? 0) + amount;
    notifyListeners();
  }
}

class CapturePerformancePanel extends StatelessWidget {
  const CapturePerformancePanel({super.key, this.diagnostics});

  final CapturePerformanceDiagnostics? diagnostics;

  static const _labels = <String, String>{
    'press_to_camera_complete_ms': 'Pulsante → file fotocamera',
    'camera_take_picture_ms': 'Acquisizione fotocamera',
    'photo_probe_ms': 'Misura file e risoluzione',
    'metadata_factory_ms': 'Preparazione metadati totale',
    'metadata_preparation_ms': 'Metadati e sequenza',
    'client_sha256_ms': 'SHA-256 client (somma passate)',
    'host_sha256_ms': 'SHA-256 host (somma passate)',
    'local_archive_ms': 'Archiviazione locale totale',
    'local_copy_hash_ms': 'Copia e hash archivio locale',
    'client_sqlite_ms': 'SQLite client (somma operazioni)',
    'host_sqlite_ms': 'SQLite host (somma operazioni)',
    'preview_available_ms': 'Anteprima disponibile dal tocco',
    'next_capture_available_ms': 'Riattivazione scatto successivo',
    'upload_prepare_ms': 'Preparazione upload',
    'https_roundtrip_ms': 'Round trip HTTPS',
    'host_receive_persist_ms': 'Verifica e persistenza host',
    'host_metadata_prepare_ms': 'Preparazione metadati host',
    'confirmation_available_ms': 'Conferma ricevuta dal client',
    'host_preview_available_ms': 'Immagine visibile sull’host',
    'host_stream_receive_ms': 'Ricezione stream host',
    'host_finalize_ms': 'Finalizzazione host',
  };

  static const _countLabels = <String, String>{
    'sha256_passes': 'Passate SHA-256',
    'full_file_copies': 'Copie complete file',
  };

  static const _baselineMilliseconds = <String, int>{
    'CLIENT · Acquisizione fotocamera': 1433,
    'CLIENT · SHA-256 complessivo': 1923,
    'CLIENT · SQLite': 216,
    'CLIENT · Preparazione metadati': 634,
    'CLIENT · Copia e hash archivio': 2057,
    'CLIENT · Archiviazione locale totale': 2763,
    'CLIENT · Anteprima dal tocco': 5988,
    'CLIENT · Preparazione upload': 567,
    'CLIENT · Round trip HTTPS': 5930,
    'HOST · SQLite': 67,
    'HOST · SHA-256': 573,
    'HOST · Ricezione e persistenza': 5691,
    'HOST · Immagine visibile': 1565,
  };

  @override
  Widget build(BuildContext context) {
    final source = diagnostics ?? CapturePerformanceDiagnostics.instance;
    if (!source.enabled) return const SizedBox.shrink();
    return AnimatedBuilder(
      animation: source,
      builder: (context, _) => ExpansionTile(
        tilePadding: EdgeInsets.zero,
        title: const Text('Diagnostica prestazioni'),
        subtitle: Text(
          '${source.photoProfile?.label ?? 'Profilo non disponibile'} · '
          '${source.photoBytes == null ? 'dimensione non disponibile' : _formatBytes(source.photoBytes!)} · '
          '${source.photoWidth ?? '?'}×${source.photoHeight ?? '?'} px',
        ),
        children: [
          for (final entry in source.milliseconds.entries)
            ListTile(
              dense: true,
              contentPadding: EdgeInsets.zero,
              title: Text(_labels[entry.key] ?? entry.key),
              trailing: Text('${entry.value} ms'),
            ),
          for (final entry in source.counts.entries)
            ListTile(
              dense: true,
              contentPadding: EdgeInsets.zero,
              title: Text(_countLabels[entry.key] ?? entry.key),
              trailing: Text('${entry.value}'),
            ),
          const Divider(height: 20),
          const ListTile(
            dense: true,
            contentPadding: EdgeInsets.zero,
            title: Text('Riferimento collaudo 4.4'),
            subtitle: Text('Rugged B1 client / Redmi Android host'),
          ),
          for (final entry in _baselineMilliseconds.entries)
            ListTile(
              dense: true,
              contentPadding: EdgeInsets.zero,
              title: Text(entry.key),
              trailing: Text('${entry.value} ms'),
            ),
          if (source.milliseconds.isEmpty)
            const ListTile(
              dense: true,
              contentPadding: EdgeInsets.zero,
              title: Text('In attesa di uno scatto o trasferimento.'),
            ),
        ],
      ),
    );
  }

  static String _formatBytes(int bytes) {
    if (bytes >= 1024 * 1024) {
      return '${(bytes / 1000000).toStringAsFixed(2)} MB';
    }
    return '${(bytes / 1000).toStringAsFixed(1)} KB';
  }
}
