import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_http_service.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';
import 'package:gran_volpe_plus/features/capture_media/data/capture_inbox_store.dart';
import 'package:gran_volpe_plus/features/capture_media/domain/capture_contracts.dart';
import 'package:gran_volpe_plus/features/races/data/race_database.dart';
import 'package:path/path.dart' as path;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  late _Harness harness;

  setUpAll(() {
    sqfliteFfiInit();
    databaseFactory = databaseFactoryFfi;
  });

  setUp(() async {
    harness = await _Harness.create();
  });

  tearDown(() async {
    await harness.close();
  });

  test(
    'accepts a binary image larger than one MiB and returns a receipt',
    () async {
      final bytes = List<int>.generate(1_200_000, (index) => index % 251);
      final metadata = _metadata('endpoint-large', bytes);

      final response = await harness.upload(metadata, Stream.value(bytes));

      expect(response.status, HttpStatus.created);
      expect(response.json['captureId'], metadata.captureId.value);
      expect(response.json['sha256'], metadata.sha256);
      final stored = (await harness.inbox.get(metadata.captureId))!;
      expect(await stored.file.readAsBytes(), bytes);
      expect(stored.authenticatedSourceId, harness.sourceId);
    },
  );

  test('returns the original receipt for a duplicate and retry after lost response', () async {
    final bytes = [1, 3, 5, 7, 9];
    final metadata = _metadata('endpoint-idempotent', bytes);
    final first = await harness.upload(metadata, Stream.value(bytes));
    final receiptBeforeRetry = first.json;
    final retry = await harness.upload(metadata, Stream.value(bytes));

    expect(first.status, HttpStatus.created);
    expect(retry.status, HttpStatus.ok);
    expect(retry.json, receiptBeforeRetry);
    expect(
      await harness.database.rawQuery('SELECT * FROM capture_inbox'),
      hasLength(1),
    );
  });

  test(
    'rejects missing and malformed headers before reading an image',
    () async {
      final metadata = _metadata('endpoint-bad-headers', [1, 2, 3]);
      final missing = await harness.upload(
        metadata,
        const Stream<List<int>>.empty(),
        omitHeaders: true,
        contentLength: 0,
      );
      expect(missing.status, HttpStatus.badRequest);

      final malformed = await harness.upload(
        metadata,
        Stream.value([1, 2, 3]),
        headerOverrides: const {'x-capture-sequence': '0'},
      );
      expect(malformed.status, HttpStatus.badRequest);
    },
  );

  test('rejects missing Content-Length and unsupported MIME types', () async {
    final metadata = _metadata('endpoint-length', [2, 4, 6]);
    final chunked = await harness.upload(
      metadata,
      Stream.value([2, 4, 6]),
      chunked: true,
    );
    expect(chunked.status, HttpStatus.badRequest);

    final invalidMime = await harness.upload(
      metadata,
      Stream.value([2, 4, 6]),
      headerOverrides: const {'content-type': 'text/plain'},
    );
    expect(invalidMime.status, HttpStatus.badRequest);
  });

  test(
    'returns 422 for a truncated, excessive or hash-mismatched body',
    () async {
      final service = CaptureSessionHttpService(
        harness.started.session,
        captureInboxStore: harness.inbox,
      );
      final grant = harness.started.session.authorizeCaptureTransfer(
        harness.sourceCredential,
      )!;
      final expected = [1, 2, 3, 4];
      final metadata = _metadata('endpoint-body-length', expected);

      Future<LocalTransportResponse> directBody(List<int> bytes, String id) {
        final item = _metadata(id, expected);
        return service.handleStreaming(
          LocalTransportStreamRequest(
            method: 'PUT',
            path: '/v2/captures/$id',
            headers: {
              'content-type': item.mimeType,
              'content-length': item.byteLength.toString(),
              'x-capture-device-id': item.deviceId.value,
              'x-capture-sequence': item.sequence.toString(),
              'x-captured-at': item.capturedAt.toIso8601String(),
              'x-capture-sha256': item.sha256,
            },
            contentLength: item.byteLength,
            body: Stream.value(bytes),
            authorizationContext: grant,
          ),
        );
      }

      final truncated = await directBody([1, 2, 3], 'endpoint-truncated');
      final excessive = await directBody([1, 2, 3, 4, 5], 'endpoint-excessive');
      final badHash = await harness.upload(
        metadata,
        Stream.value(expected),
        headerOverrides: {'x-capture-sha256': '0' * 64},
      );

      expect(truncated.statusCode, HttpStatus.unprocessableEntity);
      expect(excessive.statusCode, HttpStatus.unprocessableEntity);
      expect(badHash.status, HttpStatus.unprocessableEntity);
    },
  );

  test('maps oversize and exhausted quota to 413 and 503', () async {
    await harness.inbox.updateLimits(
      CaptureInboxLimits(maxPhotoBytes: 16, quotaBytes: 16),
    );
    final tooLargeBytes = List<int>.filled(17, 4);
    final tooLarge = await harness.upload(
      _metadata('endpoint-too-large', tooLargeBytes),
      Stream.value(tooLargeBytes),
    );
    expect(tooLarge.status, HttpStatus.requestEntityTooLarge);

    final firstBytes = List<int>.filled(10, 5);
    final first = await harness.upload(
      _metadata('endpoint-quota-first', firstBytes),
      Stream.value(firstBytes),
    );
    final secondBytes = List<int>.filled(7, 6);
    final second = await harness.upload(
      _metadata('endpoint-quota-second', secondBytes),
      Stream.value(secondBytes),
    );
    expect(first.status, HttpStatus.created);
    expect(second.status, HttpStatus.serviceUnavailable);
  });

  test(
    'rejects absent, invalid, pairing and unapproved source credentials',
    () async {
      final metadata = _metadata('endpoint-auth', [4, 3, 2, 1]);
      for (final credential in <String?>[
        null,
        'not-a-source-token',
        harness.started.initialPairingOffer.token,
        generateSecureToken(32),
      ]) {
        final response = await harness.upload(
          metadata,
          Stream.value([4, 3, 2, 1]),
          credential: credential,
          omitAuthorization: credential == null,
        );
        expect(response.status, HttpStatus.unauthorized);
      }
      expect(await harness.inbox.get(metadata.captureId), isNull);
      await harness.started.session.terminate();
      final revoked = await harness.upload(
        metadata,
        Stream.value([4, 3, 2, 1]),
      );
      expect(revoked.status, HttpStatus.unauthorized);
    },
  );

  test(
    'returns 403 for an authenticated source whose transfer grant was revoked',
    () async {
      expect(
        harness.started.session.revokeCaptureTransferGrant(harness.sourceId),
        isTrue,
      );
      final bytes = [7, 5, 3, 1];
      final response = await harness.upload(
        _metadata('endpoint-transfer-forbidden', bytes),
        Stream.value(bytes),
      );
      expect(response.status, HttpStatus.forbidden);
      expect(
        await harness.inbox.get(CaptureId('endpoint-transfer-forbidden')),
        isNull,
      );
    },
  );

  test('binds a declared device ID to the authenticated source and rejects conflicts', () async {
    final bytes = [1, 1, 2, 3];
    final firstMetadata = _metadata('endpoint-device-a', bytes);
    final first = await harness.upload(firstMetadata, Stream.value(bytes));
    final secondMetadata = _metadata(
      'endpoint-device-b',
      bytes,
      deviceId: 'other-declared-device',
    );
    final second = await harness.upload(secondMetadata, Stream.value(bytes));

    expect(first.status, HttpStatus.created);
    expect(second.status, HttpStatus.conflict);
    final bindings = await harness.database.query('capture_source_identity');
    expect(bindings, hasLength(1));
    expect(bindings.single['authenticated_source_id'], harness.sourceId);
    expect(bindings.single['device_id'], firstMetadata.deviceId.value);
  });

  test(
    'returns 409 for conflicting capture metadata and 405 for another method',
    () async {
      final firstBytes = [1, 2, 3];
      final metadata = _metadata('endpoint-conflict', firstBytes);
      await harness.upload(metadata, Stream.value(firstBytes));
      final conflictBytes = [7, 8, 9];
      final conflict = await harness.upload(
        _metadata('endpoint-conflict', conflictBytes),
        Stream.value(conflictBytes),
      );
      final method = await harness.request(
        method: 'GET',
        path: '/v2/captures/${metadata.captureId.value}',
        credential: harness.sourceCredential,
      );

      expect(conflict.status, HttpStatus.conflict);
      expect(method.status, HttpStatus.methodNotAllowed);
    },
  );

  test(
    'returns 404 for an unknown route with a valid source credential',
    () async {
      final response = await harness.request(
        method: 'POST',
        path: '/v2/not-a-route',
        credential: harness.sourceCredential,
        jsonBody: const {},
      );
      expect(response.status, HttpStatus.notFound);
    },
  );

  test(
    'keeps heartbeat responsive while an upload stream is in progress',
    () async {
      final bytes = List<int>.generate(128 * 1024, (index) => index % 239);
      final metadata = _metadata('endpoint-heartbeat-during-upload', bytes);
      final bodyStarted = Completer<void>();
      final releaseBody = Completer<void>();
      final pending = await harness.beginUpload(
        metadata,
        _gatedBody(bytes, bodyStarted, releaseBody.future),
      );
      await bodyStarted.future.timeout(const Duration(seconds: 5));

      final heartbeat = await harness.request(
        method: 'POST',
        path: '/v1/heartbeat',
        credential: harness.sourceCredential,
        jsonBody: {
          'sessionId': harness.started.session.sessionId,
          'sourceId': harness.sourceId,
        },
      );
      expect(heartbeat.status, HttpStatus.ok);
      releaseBody.complete();
      expect((await pending.finish()).status, HttpStatus.created);
    },
  );

  test('accepts concurrent uploads without interleaving their files', () async {
    final firstBytes = List<int>.generate(48 * 1024, (index) => index % 251);
    final secondBytes = List<int>.generate(
      48 * 1024,
      (index) => (index + 7) % 251,
    );
    final firstMetadata = _metadata('endpoint-parallel-a', firstBytes);
    final secondMetadata = _metadata('endpoint-parallel-b', secondBytes);
    final firstStarted = Completer<void>();
    final secondStarted = Completer<void>();
    final release = Completer<void>();
    final first = await harness.beginUpload(
      firstMetadata,
      _gatedBody(firstBytes, firstStarted, release.future),
    );
    await firstStarted.future.timeout(const Duration(seconds: 5));
    final second = await harness.beginUpload(
      secondMetadata,
      _gatedBody(secondBytes, secondStarted, release.future),
    );
    await secondStarted.future.timeout(const Duration(seconds: 5));
    release.complete();
    final replies = await Future.wait([first.finish(), second.finish()]);

    expect(replies.map((reply) => reply.status), [
      HttpStatus.created,
      HttpStatus.created,
    ]);
    expect(
      await (await harness.inbox.get(firstMetadata.captureId))!.file
          .readAsBytes(),
      firstBytes,
    );
    expect(
      await (await harness.inbox.get(secondMetadata.captureId))!.file
          .readAsBytes(),
      secondBytes,
    );
  });

  test(
    'does not return a receipt if the session is revoked during an upload',
    () async {
      final bytes = List<int>.filled(32 * 1024, 17);
      final metadata = _metadata('endpoint-revoked-in-flight', bytes);
      final bodyStarted = Completer<void>();
      final releaseBody = Completer<void>();
      final pending = await harness.beginUpload(
        metadata,
        _gatedBody(bytes, bodyStarted, releaseBody.future),
      );
      await bodyStarted.future.timeout(const Duration(seconds: 5));
      await harness.started.session.terminate();
      releaseBody.complete();

      final response = await pending.finish();
      expect(response.status, HttpStatus.unauthorized);
    },
  );

  test(
    'applies the upload idle timeout and does not issue a receipt',
    () async {
      final service = CaptureSessionHttpService(
        harness.started.session,
        captureInboxStore: harness.inbox,
      );
      final grant = harness.started.session.authorizeCaptureTransfer(
        harness.sourceCredential,
      )!;
      final bytes = <int>[1, 2, 3];
      final metadata = _metadata('endpoint-idle-timeout', bytes);
      final body = StreamController<List<int>>();

      final response = await service.handleStreaming(
        LocalTransportStreamRequest(
          method: 'PUT',
          path: '/v2/captures/${metadata.captureId.value}',
          headers: {
            'content-type': metadata.mimeType,
            'content-length': metadata.byteLength.toString(),
            'x-capture-device-id': metadata.deviceId.value,
            'x-capture-sequence': metadata.sequence.toString(),
            'x-captured-at': metadata.capturedAt.toIso8601String(),
            'x-capture-sha256': metadata.sha256,
          },
          contentLength: metadata.byteLength,
          body: body.stream.timeout(const Duration(milliseconds: 20)),
          authorizationContext: grant,
        ),
      );
      await body.close();

      expect(response.statusCode, HttpStatus.requestTimeout);
      expect(await harness.inbox.get(metadata.captureId), isNull);
    },
  );
}

class _Harness {
  _Harness({
    required this.directory,
    required this.database,
    required this.inbox,
    required this.started,
    required this.host,
    required this.sourceCredential,
    required this.sourceId,
    required this.client,
  });

  final Directory directory;
  final Database database;
  final CaptureInboxStore inbox;
  final CaptureSessionStart started;
  final CaptureSessionHost host;
  final String sourceCredential;
  final String sourceId;
  final HttpClient client;

  static Future<_Harness> create({CaptureInboxLimits? limits}) async {
    final directory = await Directory.systemTemp.createTemp('capture_upload_');
    final database = await RaceDatabase().open(
      databasePath: path.join(directory.path, 'race.db'),
    );
    final inbox = await CaptureInboxStore.open(
      database: database,
      rootDirectory: Directory(path.join(directory.path, 'inbox')),
      limits: limits ?? CaptureInboxLimits(maxPhotoBytes: 2 * 1024 * 1024),
    );
    final started = CaptureSession.start();
    final sourceCredential = generateSecureToken(32);
    final requestId = generateSecureToken(16);
    final pairingGrant = started.session.authorizePairingToken(
      started.initialPairingOffer.token,
    )!;
    final pairing = await started.session.requestPairing(
      grant: pairingGrant,
      requestSessionId: started.session.sessionId,
      requestId: requestId,
      sourceCredential: sourceCredential,
    );
    final approval = await started.session.approvePairingRequest(requestId);
    if (!pairing.succeeded || !approval.succeeded) {
      throw StateError('Unable to prepare approved source test identity.');
    }
    final sourceId = started.session.sources.single.sourceId;
    final host = await CaptureSessionHost.bind(
      session: started.session,
      ipv4Address: InternetAddress.loopbackIPv4.address,
      captureInboxStore: inbox,
    );
    final client = HttpClient(context: SecurityContext(withTrustedRoots: false))
      ..badCertificateCallback = (_, _, _) => true;
    return _Harness(
      directory: directory,
      database: database,
      inbox: inbox,
      started: started,
      host: host,
      sourceCredential: sourceCredential,
      sourceId: sourceId,
      client: client,
    );
  }

  Future<_Reply> upload(
    CaptureMetadata metadata,
    Stream<List<int>> body, {
    String? credential,
    bool omitAuthorization = false,
    bool omitHeaders = false,
    bool chunked = false,
    int? contentLength,
    Map<String, String> headerOverrides = const {},
  }) async {
    final headers = <String, String>{
      HttpHeaders.contentTypeHeader: metadata.mimeType,
      'x-capture-device-id': metadata.deviceId.value,
      'x-capture-sequence': metadata.sequence.toString(),
      'x-captured-at': metadata.capturedAt.toIso8601String(),
      'x-capture-sha256': metadata.sha256,
      ...headerOverrides,
    };
    if (omitHeaders) headers.clear();
    return _send(
      method: 'PUT',
      path: '/v2/captures/${metadata.captureId.value}',
      credential: omitAuthorization ? null : (credential ?? sourceCredential),
      body: body,
      headers: headers,
      chunked: chunked,
      contentLength: contentLength ?? metadata.byteLength,
    );
  }

  Future<_PendingUpload> beginUpload(
    CaptureMetadata metadata,
    Stream<List<int>> body,
  ) async {
    final request = await client.openUrl(
      'PUT',
      Uri(
        scheme: 'https',
        host: host.bindAddress,
        port: host.port,
        path: '/v2/captures/${metadata.captureId.value}',
      ),
    );
    request.headers
      ..set(HttpHeaders.authorizationHeader, 'Bearer $sourceCredential')
      ..set(HttpHeaders.contentTypeHeader, metadata.mimeType)
      ..set('x-capture-device-id', metadata.deviceId.value)
      ..set('x-capture-sequence', metadata.sequence.toString())
      ..set('x-captured-at', metadata.capturedAt.toIso8601String())
      ..set('x-capture-sha256', metadata.sha256);
    request.contentLength = metadata.byteLength;
    final write = request.addStream(body);
    return _PendingUpload(write, () async => _readReply(await request.close()));
  }

  Future<_Reply> request({
    required String method,
    required String path,
    String? credential,
    Map<String, Object?>? jsonBody,
  }) async {
    final headers = <String, String>{};
    if (credential != null) {
      headers[HttpHeaders.authorizationHeader] = 'Bearer $credential';
    }
    if (jsonBody != null) {
      headers[HttpHeaders.contentTypeHeader] = 'application/json';
    }
    return _send(
      method: method,
      path: path,
      credential: null,
      body: jsonBody == null
          ? const Stream<List<int>>.empty()
          : Stream.value(utf8.encode(jsonEncode(jsonBody))),
      headers: headers,
      contentLength: jsonBody == null
          ? 0
          : utf8.encode(jsonEncode(jsonBody)).length,
    );
  }

  Future<_Reply> _send({
    required String method,
    required String path,
    required String? credential,
    required Stream<List<int>> body,
    required Map<String, String> headers,
    required int contentLength,
    bool chunked = false,
  }) async {
    final request = await client.openUrl(
      method,
      Uri(scheme: 'https', host: host.bindAddress, port: host.port, path: path),
    );
    headers.forEach(request.headers.set);
    if (credential != null &&
        !headers.containsKey(HttpHeaders.authorizationHeader)) {
      request.headers.set(
        HttpHeaders.authorizationHeader,
        'Bearer $credential',
      );
    }
    if (chunked) {
      request.contentLength = -1;
    } else {
      request.contentLength = contentLength;
    }
    await request.addStream(body);
    return _readReply(await request.close());
  }

  Future<void> close() async {
    client.close(force: true);
    await host.close();
    await database.close();
    await directory.delete(recursive: true);
  }

  Future<_Reply> _readReply(HttpClientResponse response) async {
    final builder = BytesBuilder(copy: false);
    await for (final chunk in response) {
      builder.add(chunk);
    }
    final bytes = builder.takeBytes();
    final decoded = bytes.isEmpty
        ? <String, dynamic>{}
        : jsonDecode(utf8.decode(bytes));
    return _Reply(response.statusCode, decoded as Map<String, dynamic>);
  }
}

class _PendingUpload {
  const _PendingUpload(this.write, this.readResponse);

  final Future<void> write;
  final Future<_Reply> Function() readResponse;

  Future<_Reply> finish() async {
    await write;
    return readResponse();
  }
}

class _Reply {
  const _Reply(this.status, this.json);

  final int status;
  final Map<String, dynamic> json;
}

CaptureMetadata _metadata(
  String id,
  List<int> bytes, {
  String deviceId = 'device-auth-binding',
}) => CaptureMetadata(
  captureId: CaptureId(id),
  deviceId: CaptureDeviceId(deviceId),
  sequence: 1,
  capturedAt: DateTime.utc(2026, 12, 22, 12),
  byteLength: bytes.length,
  mimeType: 'image/jpeg',
  sha256: sha256.convert(bytes).toString(),
);

Stream<List<int>> _gatedBody(
  List<int> bytes,
  Completer<void> started,
  Future<void> gate,
) async* {
  final firstEnd = bytes.length < 1024 ? bytes.length : 1024;
  yield Uint8List.fromList(bytes.sublist(0, firstEnd));
  if (!started.isCompleted) started.complete();
  await gate;
  for (var offset = firstEnd; offset < bytes.length; offset += 1024) {
    final end = (offset + 1024 < bytes.length) ? offset + 1024 : bytes.length;
    yield Uint8List.fromList(bytes.sublist(offset, end));
  }
}
