import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';

import '../../capture_media/application/capture_performance_diagnostics.dart';
import '../../capture_media/data/capture_outbox_store.dart';
import '../../capture_media/domain/capture_contracts.dart';
import '../data/local_https_transport.dart';
import 'capture_session_client.dart';

class CaptureTransferCancellation {
  final Completer<void> _cancelled = Completer<void>();

  Future<void> get whenCancelled => _cancelled.future;
  bool get isCancelled => _cancelled.isCompleted;

  void cancel() {
    if (!_cancelled.isCompleted) _cancelled.complete();
  }
}

class CaptureImageTransferResult {
  const CaptureImageTransferResult({
    required this.receipt,
    required this.createdOnHost,
  });

  final CaptureReceipt receipt;
  final bool createdOnHost;
}

class CaptureImageTransferException implements Exception {
  const CaptureImageTransferException(
    this.message, {
    this.statusCode,
    this.cause,
  });

  final String message;
  final int? statusCode;
  final Object? cause;

  @override
  String toString() => message;
}

class CaptureImageTransferCancelled implements Exception {
  const CaptureImageTransferCancelled();
}

class CaptureImageTransferClient {
  CaptureImageTransferClient({required this.outbox, required this.session});

  final CaptureOutboxStore outbox;
  final CaptureSessionClient session;
  final CapturePerformanceDiagnostics _diagnostics =
      CapturePerformanceDiagnostics.instance;
  final Set<String> _activeCaptureIds = {};

  Future<CaptureImageTransferResult> send(
    CaptureId captureId, {
    CapturePhotoProfile photoProfile = CapturePhotoProfile.standard,
    CaptureTransferCancellation? cancellation,
    void Function(String status)? onStatus,
  }) async {
    if (!_activeCaptureIds.add(captureId.value)) {
      throw const CaptureImageTransferException(
        'Questa fotografia è già in trasferimento.',
      );
    }
    try {
      final prepareWatch = Stopwatch()..start();
      if (cancellation?.isCancelled ?? false) {
        throw const CaptureImageTransferCancelled();
      }
      var binding = session.transferBinding;
      if (binding == null) {
        throw const CaptureImageTransferException(
          'La sessione host non è più autorizzata. Riconnettiti e riprova.',
        );
      }
      var entry = await outbox.capture(captureId);
      if (entry == null) {
        throw const CaptureImageTransferException(
          'La fotografia non è più presente nell’outbox.',
        );
      }
      if (entry.status == CaptureOutboxStatus.received) {
        throw const CaptureImageTransferException(
          'Questa fotografia risulta già ricevuta dall’host.',
        );
      }

      if (entry.status == CaptureOutboxStatus.queued ||
          entry.status == CaptureOutboxStatus.awaitingExplicitAuthorization) {
        onStatus?.call('Autorizzazione manuale del trasferimento');
        await outbox.authorizePendingCaptures(
          deviceId: entry.deviceId,
          binding: binding,
          captureIds: [captureId],
        );
        entry = (await outbox.capture(captureId))!;
      }
      if (entry.status == CaptureOutboxStatus.authorizedForSession) {
        if (!_sameBinding(entry.resumeBinding, binding)) {
          throw const CaptureImageTransferException(
            'La fotografia è autorizzata per un’altra sessione. Riautorizzala.',
          );
        }
        await outbox.markAwaitingReceipt(
          captureId: captureId,
          binding: binding,
        );
        entry = (await outbox.capture(captureId))!;
      }
      if (entry.status != CaptureOutboxStatus.awaitingReceipt ||
          !_sameBinding(entry.resumeBinding, binding)) {
        throw const CaptureImageTransferException(
          'La fotografia richiede una nuova autorizzazione esplicita.',
        );
      }

      if (cancellation?.isCancelled ?? false) {
        throw const CaptureImageTransferCancelled();
      }
      final file = await outbox.originalFile(captureId);
      if (file == null || !await file.exists()) {
        throw const CaptureImageTransferException(
          'Il file archiviato non è disponibile per il trasferimento.',
        );
      }
      if (!session.isTransferBindingActive(binding)) {
        throw const CaptureImageTransferException(
          'La sessione host è terminata prima dell’invio.',
        );
      }
      _diagnostics.record('upload_prepare_ms', prepareWatch.elapsed);
      onStatus?.call('Invio della fotografia in corso');
      final transferWatch = Stopwatch()..start();
      final response = await session.sendCaptureBinary(
        metadata: entry.metadata,
        photoProfile: photoProfile,
        body: _verifiedFileStream(file, entry.metadata, _diagnostics),
        cancellation: cancellation?.whenCancelled,
      );
      _diagnostics.record('https_roundtrip_ms', transferWatch.elapsed);
      if (response.statusCode != 200 && response.statusCode != 201) {
        throw CaptureImageTransferException(
          _httpErrorMessage(response.statusCode),
          statusCode: response.statusCode,
        );
      }
      final receipt = _decodeReceipt(response.body);
      _diagnostics.record('confirmation_available_ms', transferWatch.elapsed);
      if (!receipt.acknowledges(entry.metadata)) {
        throw const CaptureImageTransferException(
          'La ricevuta dell’host non corrisponde alla fotografia inviata.',
        );
      }
      if (!session.isTransferBindingActive(binding)) {
        throw const CaptureImageTransferException(
          'La sessione è terminata prima di salvare la ricevuta. Riprova dalla sessione approvata.',
        );
      }
      onStatus?.call('Ricevuta valida; archiviazione locale');
      await outbox.acknowledgeReceipt(receipt: receipt, binding: binding);
      return CaptureImageTransferResult(
        receipt: receipt,
        createdOnHost: response.statusCode == 201,
      );
    } on LocalHttpsRequestCancelled {
      throw const CaptureImageTransferCancelled();
    } on LocalHttpsTransportException catch (error) {
      throw CaptureImageTransferException(
        'Trasferimento interrotto: ${error.message}',
        cause: error,
      );
    } on FormatException catch (error) {
      throw CaptureImageTransferException(
        'L’host ha restituito una ricevuta non valida.',
        cause: error,
      );
    } finally {
      _activeCaptureIds.remove(captureId.value);
    }
  }

  static CaptureReceipt _decodeReceipt(List<int> bytes) {
    final decoded = jsonDecode(utf8.decode(bytes));
    if (decoded is! Map<String, dynamic> ||
        decoded['captureId'] is! String ||
        decoded['sha256'] is! String ||
        decoded['receivedAt'] is! String ||
        !(decoded['receivedAt'] as String).endsWith('Z')) {
      throw const FormatException('Invalid capture receipt.');
    }
    final receivedAt = DateTime.tryParse(decoded['receivedAt'] as String);
    if (receivedAt == null) {
      throw const FormatException('Invalid receipt timestamp.');
    }
    return CaptureReceipt(
      captureId: CaptureId(decoded['captureId'] as String),
      sha256: decoded['sha256'] as String,
      receivedAt: receivedAt,
    );
  }

  static String _httpErrorMessage(int statusCode) => switch (statusCode) {
    400 => 'Richiesta di trasferimento non valida.',
    401 => 'Sessione non autenticata. Ricollega il dispositivo.',
    403 => 'Questa sorgente non dispone del grant di trasferimento.',
    404 => 'Endpoint immagini non disponibile sull’host.',
    408 => 'Trasferimento scaduto; l’originale è conservato.',
    409 => 'L’host segnala un conflitto per questa fotografia.',
    413 => 'La fotografia supera il limite dell’host.',
    422 => 'L’host non ha verificato dimensione o hash.',
    503 => 'Inbox host occupata o non disponibile. Riprova manualmente.',
    _ => 'L’host ha rifiutato il trasferimento (HTTP $statusCode).',
  };

  static bool _sameBinding(
    CaptureSessionBinding? left,
    CaptureSessionBinding right,
  ) => left?.sessionId == right.sessionId && left?.sourceId == right.sourceId;
}

Stream<List<int>> _verifiedFileStream(
  File file,
  CaptureMetadata metadata,
  CapturePerformanceDiagnostics diagnostics,
) async* {
  final sink = _TransferDigestSink();
  final digestInput = sha256.startChunkedConversion(sink);
  var totalBytes = 0;
  await for (final chunk in file.openRead()) {
    totalBytes += chunk.length;
    final hashWatch = Stopwatch()..start();
    digestInput.add(chunk);
    diagnostics.record('client_sha256_ms', hashWatch.elapsed, accumulate: true);
    yield chunk;
  }
  digestInput.close();
  diagnostics.count('sha256_passes');
  if (totalBytes != metadata.byteLength ||
      sink.digest.toString() != metadata.sha256) {
    throw const CaptureImageTransferException(
      'Il file locale non supera la verifica di dimensione e SHA-256.',
    );
  }
}

class _TransferDigestSink implements Sink<Digest> {
  late Digest digest;

  @override
  void add(Digest value) => digest = value;

  @override
  void close() {}
}
