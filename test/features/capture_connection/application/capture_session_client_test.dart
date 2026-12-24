import 'dart:async';
import 'dart:convert';
import 'dart:math';

import 'package:connectivity_plus/connectivity_plus.dart';
import 'package:fake_async/fake_async.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_client.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_http_service.dart';
import 'package:gran_volpe_plus/features/capture_connection/application/capture_session_routes.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';

void main() {
  group('CaptureSessionClient', () {
    test('retries pairing idempotently after the response is lost', () async {
      final sessionTokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: sessionTokens.generate,
      );
      final host = await CaptureSessionHost.bind(
        session: started.session,
        ipv4Address: '127.0.0.1',
      );
      addTearDown(host.close);

      final innerTransport = connectLocalHttps(
        ipv4Address: host.bindAddress,
        port: host.port,
        certificateSha256: host.certificateSha256,
      );
      final transport = _DropFirstResponseTransport(innerTransport)
        ..dropPathOnce = pairingPath;
      final client = CaptureSessionClient(
        sessionId: started.session.sessionId,
        pairingToken: started.initialPairingOffer.token,
        transport: transport,
        secureTokenGenerator: _TokenGenerator().generate,
      );
      addTearDown(client.close);

      await expectLater(client.pair(), throwsA(isA<_ResponseLost>()));
      expect(started.session.sources, isEmpty);
      final pending = started.session.pendingPairingRequests.single;
      expect(pending.comparisonCode, client.comparisonCode);
      await started.session.approvePairingRequest(pending.requestId);

      final retry = await client.pair();
      expect(retry.created, isFalse);
      expect(retry.sourceId, started.session.sources.single.sourceId);
      expect(started.session.sources, hasLength(1));
    });

    test('V1 cannot pair and an unapproved client cannot heartbeat', () async {
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
      );
      final host = await CaptureSessionHost.bind(
        session: started.session,
        ipv4Address: '127.0.0.1',
      );
      addTearDown(host.close);
      final client = connectLocalHttps(
        ipv4Address: host.bindAddress,
        port: host.port,
        certificateSha256: host.certificateSha256,
      );
      addTearDown(client.close);

      final legacyPairing = await client.send(
        method: 'POST',
        path: legacyPairingPath,
        headers: {
          'authorization': 'Bearer ${started.initialPairingOffer.token}',
        },
        body: utf8.encode(
          jsonEncode({
            'sessionId': started.session.sessionId,
            'requestId': 'a' * 22,
            'sourceCredential': 'b' * 43,
          }),
        ),
      );
      expect(legacyPairing.statusCode, 401);

      final unauthenticatedApproval = await client.send(
        method: 'POST',
        path: '/v2/pair/approve',
        headers: {
          'authorization': 'Bearer ${started.initialPairingOffer.token}',
        },
      );
      expect(unauthenticatedApproval.statusCode, 401);

      final clientTokens = _TokenGenerator();
      final requestId = clientTokens.generate(16);
      final sourceCredential = clientTokens.generate(32);
      final pending = await client.send(
        method: 'POST',
        path: pairingPath,
        headers: {
          'authorization': 'Bearer ${started.initialPairingOffer.token}',
        },
        body: utf8.encode(
          jsonEncode({
            'sessionId': started.session.sessionId,
            'requestId': requestId,
            'sourceCredential': sourceCredential,
          }),
        ),
      );
      expect(pending.statusCode, 202);

      final heartbeatWithPairingToken = await client.send(
        method: 'POST',
        path: heartbeatPath,
        headers: {
          'authorization': 'Bearer ${started.initialPairingOffer.token}',
        },
        body: utf8.encode(
          jsonEncode({
            'sessionId': started.session.sessionId,
            'sourceId': 'source_not-paired',
          }),
        ),
      );
      expect(heartbeatWithPairingToken.statusCode, 401);

      final heartbeatBeforeApproval = await client.send(
        method: 'POST',
        path: heartbeatPath,
        headers: {'authorization': 'Bearer $sourceCredential'},
        body: utf8.encode(
          jsonEncode({
            'sessionId': started.session.sessionId,
            'sourceId': 'source_not-approved',
          }),
        ),
      );
      expect(heartbeatBeforeApproval.statusCode, 401);

      final pendingStatus = await client.send(
        method: 'POST',
        path: pairingStatusPath,
        headers: {'authorization': 'Bearer $sourceCredential'},
        body: utf8.encode(
          jsonEncode({
            'sessionId': started.session.sessionId,
            'requestId': requestId,
          }),
        ),
      );
      expect(pendingStatus.statusCode, 202);

      final heartbeatWithUnknownCredential = await client.send(
        method: 'POST',
        path: heartbeatPath,
        headers: {'authorization': 'Bearer ${'z' * 43}'},
      );
      expect(heartbeatWithUnknownCredential.statusCode, 401);

      final unknownRoute = await client.send(
        method: 'POST',
        path: '/v1/unknown',
        headers: {
          'authorization': 'Bearer ${started.initialPairingOffer.token}',
        },
      );
      expect(unknownRoute.statusCode, 401);
    });

    test(
      'sends heartbeat at five seconds and reconnects with same identity',
      () {
        fakeAsync((async) {
          final transport = _MemoryTransport(failingHeartbeatAttempts: 1);
          final client = CaptureSessionClient(
            sessionId: 'session_test',
            pairingToken: 'pairing_test',
            transport: transport,
            connectivityChanges: _noConnectivityEvents,
            secureTokenGenerator: _TokenGenerator().generate,
          );
          var paired = false;
          client.pair().then((_) => paired = true);
          async.flushMicrotasks();
          expect(paired, isFalse);
          async.elapse(pairingStatusPollInterval);
          async.flushMicrotasks();
          expect(paired, isTrue);
          final sourceId = client.sourceId;

          final statuses = <SessionClientStatus>[];
          client.startHeartbeats(onStatusChanged: statuses.add);
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 1);
          expect(client.status, SessionClientStatus.disconnected);

          async.elapse(const Duration(seconds: 2));
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 2);
          expect(transport.heartbeatTimeouts, [
            localHttpsHeartbeatTimeout,
            localHttpsHeartbeatTimeout,
          ]);
          expect(client.status, SessionClientStatus.connected);
          expect(client.sourceId, sourceId);
          expect(transport.heartbeatCredentials[0], isNotNull);
          expect(
            transport.heartbeatCredentials[1],
            transport.heartbeatCredentials[0],
          );
          expect(statuses, contains(SessionClientStatus.disconnected));
          expect(statuses, contains(SessionClientStatus.connected));

          async.elapse(sourceHeartbeatInterval);
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 3);
          expect(client.sourceId, sourceId);
          client.close();
        });
      },
    );

    test('retries use the configured capped backoff', () {
      fakeAsync((async) {
        final transport = _MemoryTransport(failingHeartbeatAttempts: 7);
        final client = CaptureSessionClient(
          sessionId: 'session_test',
          pairingToken: 'pairing_test',
          transport: transport,
          connectivityChanges: _noConnectivityEvents,
          secureTokenGenerator: _TokenGenerator().generate,
        );
        var paired = false;
        client.pair().then((_) => paired = true);
        async.flushMicrotasks();
        async.elapse(pairingStatusPollInterval);
        async.flushMicrotasks();
        expect(paired, isTrue);

        client.startHeartbeats(onStatusChanged: (_) {});
        async.flushMicrotasks();
        expect(transport.heartbeatCount, 1);
        var expectedHeartbeatCount = 1;
        for (final delaySeconds in [2, 3, 5, 8, 10, 10, 10]) {
          async.elapse(Duration(seconds: delaySeconds - 1));
          async.flushMicrotasks();
          expect(transport.heartbeatCount, expectedHeartbeatCount);
          async.elapse(const Duration(seconds: 1));
          async.flushMicrotasks();
          expectedHeartbeatCount++;
          expect(transport.heartbeatCount, expectedHeartbeatCount);
        }
        expect(transport.heartbeatCount, 8);
        client.close();
      });
    });

    test(
      'Wi-Fi restoration and app resume retry without pairing or overlap',
      () {
        fakeAsync((async) {
          final connectivity = StreamController<List<ConnectivityResult>>();
          final transport = _MemoryTransport(
            failingHeartbeatAttempts: 1,
            blockFirstHeartbeat: true,
          );
          final client = CaptureSessionClient(
            sessionId: 'session_test',
            pairingToken: 'pairing_test',
            transport: transport,
            connectivityChanges: connectivity.stream,
            secureTokenGenerator: _TokenGenerator().generate,
          );
          var paired = false;
          client.pair().then((_) => paired = true);
          async.flushMicrotasks();
          async.elapse(pairingStatusPollInterval);
          async.flushMicrotasks();
          expect(paired, isTrue);
          final sourceId = client.sourceId;

          client.startHeartbeats(onStatusChanged: (_) {});
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 1);
          expect(transport.activeHeartbeatRequests, 1);

          connectivity.add(const [ConnectivityResult.none]);
          async.flushMicrotasks();
          connectivity.add(const [ConnectivityResult.wifi]);
          async.elapse(const Duration(milliseconds: 400));
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 1);

          transport.firstHeartbeatGate.complete();
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 2);
          expect(transport.maximumActiveHeartbeatRequests, 1);
          expect(transport.pairingRequestCount, 1);
          expect(client.sourceId, sourceId);
          expect(
            transport.heartbeatCredentials[1],
            transport.heartbeatCredentials[0],
          );
          expect(client.status, SessionClientStatus.connected);

          client.onAppResumed();
          async.flushMicrotasks();
          expect(transport.heartbeatCount, 3);
          expect(transport.pairingRequestCount, 1);
          expect(transport.maximumActiveHeartbeatRequests, 1);

          client.close();
          unawaited(connectivity.close());
        });
      },
    );

    test('restarting during an in-flight heartbeat stays single-flight', () {
      fakeAsync((async) {
        final transport = _MemoryTransport(blockFirstHeartbeat: true);
        final client = CaptureSessionClient(
          sessionId: 'session_test',
          pairingToken: 'pairing_test',
          transport: transport,
          connectivityChanges: _noConnectivityEvents,
          secureTokenGenerator: _TokenGenerator().generate,
        );
        var paired = false;
        client.pair().then((_) => paired = true);
        async.flushMicrotasks();
        async.elapse(pairingStatusPollInterval);
        async.flushMicrotasks();
        expect(paired, isTrue);
        final sourceId = client.sourceId;

        client.startHeartbeats(onStatusChanged: (_) {});
        async.flushMicrotasks();
        expect(transport.activeHeartbeatRequests, 1);
        client.stopHeartbeats();
        client.startHeartbeats(onStatusChanged: (_) {});
        async.flushMicrotasks();
        expect(transport.heartbeatCount, 1);

        transport.firstHeartbeatGate.complete();
        async.flushMicrotasks();

        expect(transport.heartbeatCount, 2);
        expect(transport.maximumActiveHeartbeatRequests, 1);
        expect(transport.pairingRequestCount, 1);
        expect(client.sourceId, sourceId);
        expect(
          transport.heartbeatCredentials[1],
          transport.heartbeatCredentials[0],
        );
        expect(client.status, SessionClientStatus.connected);
        client.close();
      });
    });

    test('stops retrying after the server revokes source authorization', () {
      fakeAsync((async) {
        final transport = _MemoryTransport(revokeHeartbeat: true);
        final client = CaptureSessionClient(
          sessionId: 'session_test',
          pairingToken: 'pairing_test',
          transport: transport,
          connectivityChanges: _noConnectivityEvents,
          secureTokenGenerator: _TokenGenerator().generate,
        );
        var paired = false;
        client.pair().then((_) => paired = true);
        async.flushMicrotasks();
        async.elapse(pairingStatusPollInterval);
        async.flushMicrotasks();
        expect(paired, isTrue);

        client.startHeartbeats(onStatusChanged: (_) {});
        async.flushMicrotasks();
        expect(transport.heartbeatCount, 1);
        expect(client.status, SessionClientStatus.sessionEnded);

        async.elapse(const Duration(minutes: 1));
        async.flushMicrotasks();
        expect(transport.heartbeatCount, 1);
        client.close();
      });
    });

    test('a rejected pairing never starts heartbeats', () {
      fakeAsync((async) {
        final transport = _MemoryTransport(rejectPairing: true);
        final client = CaptureSessionClient(
          sessionId: 'session_test',
          pairingToken: 'pairing_test',
          transport: transport,
          connectivityChanges: _noConnectivityEvents,
          secureTokenGenerator: _TokenGenerator().generate,
        );
        Object? failure;
        client.pair().catchError((error) {
          failure = error;
          return const SessionPairingResult(
            sessionId: 'session_test',
            sourceId: '',
            created: false,
          );
        });
        async.flushMicrotasks();
        async.elapse(pairingStatusPollInterval);
        async.flushMicrotasks();

        expect(failure, isA<PairingRejectedException>());
        expect(client.status, SessionClientStatus.pairingRejected);
        expect(transport.heartbeatCount, 0);
        client.close();
      });
    });

    test(
      'HTTPS pairing, authentication, heartbeat and local revocation',
      () async {
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          secureTokenGenerator: tokens.generate,
        );
        final host = await CaptureSessionHost.bind(
          session: started.session,
          ipv4Address: '127.0.0.1',
        );
        final innerTransport = connectLocalHttps(
          ipv4Address: host.bindAddress,
          port: host.port,
          certificateSha256: host.certificateSha256,
        );
        final transport = _DropFirstResponseTransport(innerTransport)
          ..dropPathOnce = pairingPath;
        final client = CaptureSessionClient(
          sessionId: started.session.sessionId,
          pairingToken: started.initialPairingOffer.token,
          transport: transport,
          secureTokenGenerator: _TokenGenerator().generate,
        );
        addTearDown(client.close);

        await expectLater(client.pair(), throwsA(isA<_ResponseLost>()));
        expect(started.session.sources, isEmpty);
        final retry = client.pair();
        await _waitForPendingRequest(started.session);
        final pending = started.session.pendingPairingRequests.single;
        expect(pending.comparisonCode, client.comparisonCode);
        await started.session.approvePairingRequest(pending.requestId);
        final paired = await retry;
        expect(paired.created, isFalse);
        expect(started.session.sources, hasLength(1));

        await client.sendHeartbeat();
        expect(
          started.session.sources.single.status,
          SourceConnectionStatus.connected,
        );
        expect(started.session.sources.single.sourceId, paired.sourceId);

        await host.close();
        expect(started.session.isActive, isFalse);
        expect(started.session.sources, isEmpty);
        expect(
          started.session.authorizePairingToken(
            started.initialPairingOffer.token,
          ),
          isNull,
        );
      },
    );

    test('host rejection is reported and never creates a source', () async {
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
      );
      final host = await CaptureSessionHost.bind(
        session: started.session,
        ipv4Address: '127.0.0.1',
      );
      addTearDown(host.close);
      final client = CaptureSessionClient(
        sessionId: started.session.sessionId,
        pairingToken: started.initialPairingOffer.token,
        transport: connectLocalHttps(
          ipv4Address: host.bindAddress,
          port: host.port,
          certificateSha256: host.certificateSha256,
        ),
        secureTokenGenerator: _TokenGenerator().generate,
      );
      addTearDown(client.close);

      final pairing = client.pair();
      await _waitForPendingRequest(started.session);
      final pending = started.session.pendingPairingRequests.single;
      expect(pending.comparisonCode, client.comparisonCode);
      await started.session.rejectPairingRequest(pending.requestId);

      await expectLater(pairing, throwsA(isA<PairingRejectedException>()));
      expect(started.session.sources, isEmpty);
      expect(client.status, SessionClientStatus.pairingRejected);
    });
  });
}

Future<void> _waitForPendingRequest(CaptureSession session) async {
  final timeout = Stopwatch()..start();
  while (session.pendingPairingRequests.isEmpty &&
      timeout.elapsed < const Duration(seconds: 5)) {
    await Future<void>.delayed(const Duration(milliseconds: 10));
  }
  if (session.pendingPairingRequests.isEmpty) {
    throw TimeoutException('No pairing request was received.');
  }
}

class _DropFirstResponseTransport implements LocalHttpsClient {
  _DropFirstResponseTransport(this._inner);

  final LocalHttpsClient _inner;
  String? dropPathOnce;

  @override
  Future<LocalTransportResponse> send({
    required String method,
    required String path,
    Map<String, String> headers = const {},
    List<int> body = const [],
    Duration? timeout,
  }) async {
    final response = await _inner.send(
      method: method,
      path: path,
      headers: headers,
      body: body,
      timeout: timeout,
    );
    if (path == dropPathOnce) {
      dropPathOnce = null;
      throw const _ResponseLost();
    }
    return response;
  }

  @override
  Future<LocalTransportResponse> sendStream({
    required String method,
    required String path,
    required Map<String, String> headers,
    required int contentLength,
    required Stream<List<int>> body,
    Duration? timeout,
    Future<void>? cancellation,
  }) => _inner.sendStream(
    method: method,
    path: path,
    headers: headers,
    contentLength: contentLength,
    body: body,
    timeout: timeout,
    cancellation: cancellation,
  );

  @override
  void close() => _inner.close();
}

class _ResponseLost implements Exception {
  const _ResponseLost();
}

class _MemoryTransport implements LocalHttpsClient {
  _MemoryTransport({
    this.failingHeartbeatAttempts = 0,
    this.revokeHeartbeat = false,
    this.rejectPairing = false,
    this.blockFirstHeartbeat = false,
  });

  final int failingHeartbeatAttempts;
  final bool revokeHeartbeat;
  final bool rejectPairing;
  final bool blockFirstHeartbeat;
  int heartbeatCount = 0;
  int pairingRequestCount = 0;
  int activeHeartbeatRequests = 0;
  int maximumActiveHeartbeatRequests = 0;
  final List<String?> heartbeatCredentials = [];
  final List<Duration?> heartbeatTimeouts = [];
  final Completer<void> firstHeartbeatGate = Completer<void>();
  String? _requestId;
  bool _closed = false;

  @override
  Future<LocalTransportResponse> send({
    required String method,
    required String path,
    Map<String, String> headers = const {},
    List<int> body = const [],
    Duration? timeout,
  }) async {
    if (_closed) throw StateError('closed');
    if (path == pairingPath) {
      pairingRequestCount++;
      final request = jsonDecode(String.fromCharCodes(body)) as Map;
      _requestId = request['requestId'] as String;
      return LocalTransportResponse(
        statusCode: 202,
        headers: const {},
        body: utf8.encode(
          jsonEncode({
            'sessionId': 'session_test',
            'requestId': _requestId,
            'status': 'pending',
            'created': true,
          }),
        ),
      );
    }
    if (path == pairingStatusPath) {
      return LocalTransportResponse(
        statusCode: rejectPairing ? 403 : 200,
        headers: const {},
        body: utf8.encode(
          jsonEncode({
            'sessionId': 'session_test',
            'requestId': _requestId,
            'status': rejectPairing ? 'rejected' : 'approved',
            if (!rejectPairing) 'sourceId': 'source_test',
          }),
        ),
      );
    }
    heartbeatCount++;
    activeHeartbeatRequests++;
    maximumActiveHeartbeatRequests = max(
      maximumActiveHeartbeatRequests,
      activeHeartbeatRequests,
    );
    heartbeatCredentials.add(headers['authorization']);
    heartbeatTimeouts.add(timeout);
    try {
      if (blockFirstHeartbeat && heartbeatCount == 1) {
        await firstHeartbeatGate.future;
      }
      if (heartbeatCount <= failingHeartbeatAttempts) {
        throw const _ResponseLost();
      }
      return LocalTransportResponse(
        statusCode: revokeHeartbeat ? 401 : 200,
        headers: const {},
        body: utf8.encode(
          jsonEncode({'sessionId': 'session_test', 'sourceId': 'source_test'}),
        ),
      );
    } finally {
      activeHeartbeatRequests--;
    }
  }

  @override
  Future<LocalTransportResponse> sendStream({
    required String method,
    required String path,
    required Map<String, String> headers,
    required int contentLength,
    required Stream<List<int>> body,
    Duration? timeout,
    Future<void>? cancellation,
  }) async => LocalTransportResponse(
    statusCode: 501,
    headers: const {},
    body: const [],
  );

  @override
  void close() {
    _closed = true;
  }
}

final Stream<List<ConnectivityResult>> _noConnectivityEvents =
    const Stream<List<ConnectivityResult>>.empty();

class _TokenGenerator {
  int _counter = 1;

  String generate(int byteLength) {
    final seed = _counter++;
    return base64Url
        .encode(List<int>.generate(byteLength, (index) => (seed + index) % 256))
        .replaceAll('=', '');
  }
}
