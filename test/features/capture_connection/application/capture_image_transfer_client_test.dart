import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_image_transfer_client.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_client.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_http_service.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';
import 'package:gran_volpe_plus/features/capture_media/data/capture_inbox_store.dart';
import 'package:gran_volpe_plus/features/capture_media/data/capture_outbox_store.dart';
import 'package:gran_volpe_plus/features/capture_media/application/capture_performance_diagnostics.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  late _TransferHarness harness;
  setUp(() async => harness = await _TransferHarness.create());
  tearDown(() async => harness.close());

  test('streams an image over one MiB through pinned HTTPS and persists receipt before deletion', () async {
    final bytes = List<int>.generate(1_300_321, (index) => index % 251);
    final entry = await harness.enqueue('client-large', bytes);

    final result = await harness.transfer.send(
      entry.captureId,
      photoProfile: CapturePhotoProfile.economy,
    );

    expect(result.createdOnHost, isTrue);
    expect(result.receipt.captureId, entry.captureId);
    expect(result.receipt.sha256, entry.sha256);
    expect(
      (await harness.inbox.get(entry.captureId))!.file.lengthSync(),
      bytes.length,
    );
    expect(
      (await harness.outbox.capture(entry.captureId))!.status,
      CaptureOutboxStatus.received,
    );
    expect(await harness.outbox.originalFile(entry.captureId), isNull);
    expect(harness.transport.streamUploadCount, 1);
    expect(
      CapturePerformanceDiagnostics.instance.photoProfile,
      CapturePhotoProfile.economy,
    );
  });

  test(
    'hashes the original during upload and rejects changed local bytes',
    () async {
      final entry = await harness.enqueue('client-corrupt-upload', [
        1,
        2,
        3,
        4,
      ]);
      final file = (await harness.outbox.originalFile(entry.captureId))!;
      await file.writeAsBytes([4, 3, 2, 1], flush: true);

      await expectLater(
        harness.transfer.send(entry.captureId),
        throwsA(isA<CaptureImageTransferException>()),
      );

      expect(await harness.inbox.get(entry.captureId), isNull);
      expect(await harness.outbox.originalFile(entry.captureId), isNotNull);
      expect(
        (await harness.outbox.capture(entry.captureId))!.status,
        CaptureOutboxStatus.awaitingReceipt,
      );
    },
  );

  test('a lost response retries the same captureId and accepts the host duplicate receipt', () async {
    final entry = await harness.enqueue('client-retry-lost-response', [
      1,
      2,
      3,
      5,
      8,
    ]);
    harness.transport.dropNextUploadResponse = true;

    await expectLater(
      harness.transfer.send(entry.captureId),
      throwsA(isA<CaptureImageTransferException>()),
    );
    expect(
      (await harness.outbox.capture(entry.captureId))!.status,
      CaptureOutboxStatus.awaitingReceipt,
    );
    expect(await harness.outbox.originalFile(entry.captureId), isNotNull);
    expect((await harness.inbox.entries()), hasLength(1));

    final retry = await harness.transfer.send(entry.captureId);
    expect(retry.createdOnHost, isFalse);
    expect(retry.receipt.captureId, entry.captureId);
    expect(await harness.outbox.originalFile(entry.captureId), isNull);
    expect((await harness.inbox.entries()), hasLength(1));
  });

  test('rejects mismatched and malformed receipts and preserves the original for retry', () async {
    for (final mode in _ReceiptMutation.values) {
      final entry = await harness.enqueue('client-receipt-${mode.name}', [
        2,
        3,
        5,
        7,
      ]);
      harness.transport.mutateNextReceipt = mode;

      await expectLater(
        harness.transfer.send(entry.captureId),
        throwsA(isA<CaptureImageTransferException>()),
      );
      expect(await harness.outbox.originalFile(entry.captureId), isNotNull);
      expect(
        (await harness.outbox.capture(entry.captureId))!.status,
        CaptureOutboxStatus.awaitingReceipt,
      );

      final retry = await harness.transfer.send(entry.captureId);
      expect(retry.createdOnHost, isFalse);
      expect(await harness.outbox.originalFile(entry.captureId), isNull);
    }
  });

  test(
    'HTTP failures preserve the original and a manual retry is safe',
    () async {
      final entry = await harness.enqueue('client-http-error', [9, 7, 5, 3]);
      harness.transport.failNextUploadWith = HttpStatus.serviceUnavailable;

      await expectLater(
        harness.transfer.send(entry.captureId),
        throwsA(
          isA<CaptureImageTransferException>().having(
            (error) => error.statusCode,
            'statusCode',
            HttpStatus.serviceUnavailable,
          ),
        ),
      );
      expect(await harness.outbox.originalFile(entry.captureId), isNotNull);
      expect(await harness.inbox.get(entry.captureId), isNull);

      final retry = await harness.transfer.send(entry.captureId);
      expect(retry.createdOnHost, isTrue);
      expect(await harness.outbox.originalFile(entry.captureId), isNull);
    },
  );

  test('cancellation interrupts the request stream and conserves the local original', () async {
    final entry = await harness.enqueue(
      'client-cancel',
      List<int>.filled(128 * 1024, 17),
    );
    final cancellation = CaptureTransferCancellation();
    harness.transport.holdNextUploadAfterFirstChunk = true;
    final send = harness.transfer.send(
      entry.captureId,
      cancellation: cancellation,
    );
    await harness.transport.firstChunkSent.future.timeout(
      const Duration(seconds: 5),
    );
    cancellation.cancel();

    await expectLater(send, throwsA(isA<CaptureImageTransferCancelled>()));
    expect(await harness.outbox.originalFile(entry.captureId), isNotNull);
    expect(
      (await harness.outbox.capture(entry.captureId))!.status,
      CaptureOutboxStatus.awaitingReceipt,
    );
    harness.transport.releaseHeldBody.complete();
  });

  test('prevents concurrent sends of the same capture and leaves heartbeat working', () async {
    final entry = await harness.enqueue(
      'client-concurrent',
      List<int>.filled(96 * 1024, 23),
    );
    harness.transport.holdNextUploadResponse = true;
    final first = harness.transfer.send(entry.captureId);
    await harness.transport.responseHeld.future.timeout(
      const Duration(seconds: 5),
    );

    await expectLater(
      harness.transfer.send(entry.captureId),
      throwsA(isA<CaptureImageTransferException>()),
    );
    await harness.client.sendHeartbeat();
    harness.transport.releaseHeldResponse.complete();
    expect((await first).createdOnHost, isTrue);
  });

  test('session termination during transfer keeps the outbox file for explicit recovery', () async {
    final entry = await harness.enqueue(
      'client-session-end',
      List<int>.filled(64 * 1024, 29),
    );
    harness.transport.holdNextUploadAfterFirstChunk = true;
    final cancellation = CaptureTransferCancellation();
    final send = harness.transfer.send(
      entry.captureId,
      cancellation: cancellation,
    );
    await harness.transport.firstChunkSent.future.timeout(
      const Duration(seconds: 5),
    );
    await harness.started.session.terminate();
    cancellation.cancel();

    await expectLater(send, throwsA(isA<CaptureImageTransferCancelled>()));
    expect(await harness.outbox.originalFile(entry.captureId), isNotNull);
  });
}

enum _ReceiptMutation { wrongCaptureId, wrongHash, malformed, invalidTimestamp }

class _TransferHarness {
  _TransferHarness({
    required this.directory,
    required this.database,
    required this.started,
    required this.host,
    required this.inbox,
    required this.outbox,
    required this.client,
    required this.transport,
    required this.transfer,
  });

  final Directory directory;
  final Database database;
  final CaptureSessionStart started;
  final CaptureSessionHost host;
  final CaptureInboxStore inbox;
  final CaptureOutboxStore outbox;
  final CaptureSessionClient client;
  final _InterceptingTransport transport;
  final CaptureImageTransferClient transfer;

  static Future<_TransferHarness> create() async {
    final directory = await Directory.systemTemp.createTemp(
      'capture_transfer_',
    );
    final database = await RaceDatabase().open(
      databasePath: path.join(directory.path, 'race.db'),
    );
    final inbox = await CaptureInboxStore.open(
      database: database,
      rootDirectory: Directory(path.join(directory.path, 'inbox')),
      limits: CaptureInboxLimits(maxPhotoBytes: 2 * 1024 * 1024),
    );
    final outbox = await CaptureOutboxStore.open(
      database: database,
      rootDirectory: Directory(path.join(directory.path, 'outbox')),
      initialLimits: CaptureStorageLimits(maxPhotoBytes: 2 * 1024 * 1024),
    );
    final started = CaptureSession.start();
    final host = await CaptureSessionHost.bind(
      session: started.session,
      ipv4Address: InternetAddress.loopbackIPv4.address,
      captureInboxStore: inbox,
    );
    final pinned = connectLocalHttps(
      ipv4Address: host.bindAddress,
      port: host.port,
      certificateSha256: host.certificateSha256,
    );
    final transport = _InterceptingTransport(pinned);
    final client = CaptureSessionClient(
      sessionId: started.session.sessionId,
      pairingToken: started.initialPairingOffer.token,
      transport: transport,
      connectivityChanges: const Stream.empty(),
    );
    final pairing = client.pair();
    await _waitForPendingPairing(started.session);
    final request = started.session.pendingPairingRequests.single;
    await started.session.approvePairingRequest(request.requestId);
    await pairing.timeout(const Duration(seconds: 5));
    client.startHeartbeats(onStatusChanged: (_) {});
    await _waitUntilConnected(client);
    final transfer = CaptureImageTransferClient(
      outbox: outbox,
      session: client,
    );
    return _TransferHarness(
      directory: directory,
      database: database,
      started: started,
      host: host,
      inbox: inbox,
      outbox: outbox,
      client: client,
      transport: transport,
      transfer: transfer,
    );
  }

  Future<CaptureOutboxEntry> enqueue(String name, List<int> bytes) async {
    final file = File(path.join(directory.path, '$name.jpg'));
    await file.writeAsBytes(bytes, flush: true);
    return outbox.enqueueFile(
      sourceFile: file,
      capturedAt: DateTime.utc(2026, 12, 22, 12),
      mimeType: 'image/jpeg',
    );
  }

  Future<void> close() async {
    client.close();
    await host.close();
    await database.close();
    await directory.delete(recursive: true);
  }
}

class _InterceptingTransport implements LocalHttpsClient {
  _InterceptingTransport(this.inner);

  final LocalHttpsClient inner;
  int streamUploadCount = 0;
  bool dropNextUploadResponse = false;
  bool holdNextUploadAfterFirstChunk = false;
  bool holdNextUploadResponse = false;
  int? failNextUploadWith;
  _ReceiptMutation? mutateNextReceipt;
  final Completer<void> firstChunkSent = Completer<void>();
  final Completer<void> releaseHeldBody = Completer<void>();
  final Completer<void> responseHeld = Completer<void>();
  final Completer<void> releaseHeldResponse = Completer<void>();

  @override
  Future<LocalTransportResponse> send({
    required String method,
    required String path,
    Map<String, String> headers = const {},
    List<int> body = const [],
    Duration? timeout,
  }) => inner.send(
    method: method,
    path: path,
    headers: headers,
    body: body,
    timeout: timeout,
  );

  @override
  Future<LocalTransportResponse> sendStream({
    required String method,
    required String path,
    required Map<String, String> headers,
    required int contentLength,
    required Stream<List<int>> body,
    Duration? timeout,
    Future<void>? cancellation,
  }) async {
    streamUploadCount++;
    final failureStatus = failNextUploadWith;
    if (failureStatus != null) {
      failNextUploadWith = null;
      return LocalTransportResponse(
        statusCode: failureStatus,
        headers: const {},
        body: utf8.encode('{"error":"test_failure"}'),
      );
    }
    var outgoingBody = body;
    if (holdNextUploadAfterFirstChunk) {
      holdNextUploadAfterFirstChunk = false;
      outgoingBody = _holdAfterFirstChunk(body);
    }
    final response = await inner.sendStream(
      method: method,
      path: path,
      headers: headers,
      contentLength: contentLength,
      body: outgoingBody,
      timeout: timeout,
      cancellation: cancellation,
    );
    if (dropNextUploadResponse) {
      dropNextUploadResponse = false;
      throw const LocalHttpsTransportException(
        'Test response lost after host persistence.',
        SocketException('response lost'),
      );
    }
    final mutation = mutateNextReceipt;
    if (mutation != null) {
      mutateNextReceipt = null;
      final decoded =
          jsonDecode(utf8.decode(response.body)) as Map<String, dynamic>;
      final changed = Map<String, dynamic>.from(decoded);
      switch (mutation) {
        case _ReceiptMutation.wrongCaptureId:
          changed['captureId'] = 'another-capture';
        case _ReceiptMutation.wrongHash:
          changed['sha256'] = '0' * 64;
        case _ReceiptMutation.malformed:
          return LocalTransportResponse(
            statusCode: response.statusCode,
            headers: response.headers,
            body: utf8.encode('{broken'),
          );
        case _ReceiptMutation.invalidTimestamp:
          changed['receivedAt'] = '2026-12-22 12:00:00';
      }
      return LocalTransportResponse(
        statusCode: response.statusCode,
        headers: response.headers,
        body: utf8.encode(jsonEncode(changed)),
      );
    }
    if (holdNextUploadResponse) {
      holdNextUploadResponse = false;
      responseHeld.complete();
      await releaseHeldResponse.future;
    }
    return response;
  }

  Stream<List<int>> _holdAfterFirstChunk(Stream<List<int>> body) async* {
    var held = false;
    await for (final chunk in body) {
      yield chunk;
      if (!held) {
        held = true;
        if (!firstChunkSent.isCompleted) firstChunkSent.complete();
        await releaseHeldBody.future;
      }
    }
  }

  @override
  void close() => inner.close();
}

Future<void> _waitForPendingPairing(CaptureSession session) async {
  final stopwatch = Stopwatch()..start();
  while (session.pendingPairingRequests.isEmpty &&
      stopwatch.elapsed < const Duration(seconds: 5)) {
    await Future<void>.delayed(const Duration(milliseconds: 10));
  }
  if (session.pendingPairingRequests.isEmpty) {
    throw TimeoutException('No capture pairing request appeared.');
  }
}

Future<void> _waitUntilConnected(CaptureSessionClient client) async {
  final stopwatch = Stopwatch()..start();
  while (client.status != SessionClientStatus.connected &&
      stopwatch.elapsed < const Duration(seconds: 5)) {
    await Future<void>.delayed(const Duration(milliseconds: 10));
  }
  if (client.status != SessionClientStatus.connected) {
    throw TimeoutException('Capture session did not connect.');
  }
}
