import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';

void main() {
  group('CaptureSession', () {
    test(
      'reserves a one-use offer for an identical pending request retry',
      () async {
        final clock = _ManualClock();
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          elapsed: () => clock.elapsed,
          secureTokenGenerator: tokens.generate,
        );
        final offer = started.initialPairingOffer;
        final requestId = tokens.generate(16);
        final credential = tokens.generate(32);
        final grant = started.session.authorizePairingToken(offer.token)!;

        final first = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: credential,
        );
        final retry = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: credential,
        );

        expect(first.succeeded, isTrue);
        expect(first.created, isTrue);
        expect(retry.created, isFalse);
        expect(retry.request!.requestId, first.request!.requestId);
        expect(retry.request!.status, PairingRequestStatus.pending);
        expect(started.session.sources, isEmpty);
        final approved = await started.session.approvePairingRequest(requestId);
        expect(approved.request!.status, PairingRequestStatus.approved);
        expect(started.session.sources, hasLength(1));
      },
    );

    test(
      'rejects invalid, expired, and differently reused pairing tokens',
      () async {
        final clock = _ManualClock();
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          elapsed: () => clock.elapsed,
          secureTokenGenerator: tokens.generate,
        );
        final offer = started.initialPairingOffer;
        final requestId = tokens.generate(16);
        final credential = tokens.generate(32);

        expect(started.session.authorizePairingToken('x' * 43), isNull);
        final grant = started.session.authorizePairingToken(offer.token)!;
        final created = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: credential,
        );
        expect(created.succeeded, isTrue);

        final reused = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: tokens.generate(16),
          sourceCredential: tokens.generate(32),
        );
        expect(reused.failure, PairingFailure.pairingAlreadyUsed);
        await started.session.approvePairingRequest(requestId);
        expect(started.session.sources, hasLength(1));

        final expiredOffer = started.session.createPairingOffer();
        final expiredGrant = started.session.authorizePairingToken(
          expiredOffer.token,
        )!;
        clock.advance(pairingTokenLifetime);
        expect(
          started.session.authorizePairingToken(expiredOffer.token),
          isNull,
        );
        final expired = await started.session.requestPairing(
          grant: expiredGrant,
          requestSessionId: started.session.sessionId,
          requestId: tokens.generate(16),
          sourceCredential: tokens.generate(32),
        );
        expect(expired.failure, PairingFailure.pairingTokenExpired);
        expect(started.session.sources, hasLength(1));
      },
    );

    test('serializes simultaneous identical pairing requests', () async {
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
      );
      final grant = started.session.authorizePairingToken(
        started.initialPairingOffer.token,
      )!;
      final requestId = tokens.generate(16);
      final credential = tokens.generate(32);

      final outcomes = await Future.wait([
        started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: credential,
        ),
        started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: credential,
        ),
      ]);

      expect(
        outcomes.map((outcome) => outcome.request?.requestId).toSet(),
        hasLength(1),
      );
      expect(outcomes.where((outcome) => outcome.created), hasLength(1));
      expect(started.session.sources, isEmpty);
      await started.session.approvePairingRequest(requestId);
      expect(started.session.sources, hasLength(1));
    });

    test(
      'validates source credentials and applies heartbeat timeouts',
      () async {
        final clock = _ManualClock();
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          elapsed: () => clock.elapsed,
          secureTokenGenerator: tokens.generate,
        );
        final offer = started.initialPairingOffer;
        final credential = tokens.generate(32);
        final pairingGrant = started.session.authorizePairingToken(
          offer.token,
        )!;
        await started.session.requestPairing(
          grant: pairingGrant,
          requestSessionId: started.session.sessionId,
          requestId: tokens.generate(16),
          sourceCredential: credential,
        );
        final requestId =
            started.session.pendingPairingRequests.single.requestId;
        final paired = await started.session.approvePairingRequest(requestId);
        final sourceId = paired.request!.sourceId!;
        final sourceGrant = started.session.authorizeSourceCredential(
          credential,
        )!;

        expect(
          started.session.sources.single.status,
          SourceConnectionStatus.awaitingHeartbeat,
        );
        expect(started.session.authorizeSourceCredential('z' * 43), isNull);
        expect(started.session.authorizeSourceCredential(offer.token), isNull);
        expect(started.session.authorizePairingToken(credential), isNull);
        expect(
          await started.session.recordHeartbeat(
            grant: sourceGrant,
            requestSessionId: started.session.sessionId,
            sourceId: sourceId,
          ),
          isTrue,
        );
        expect(
          started.session.sources.single.status,
          SourceConnectionStatus.connected,
        );

        clock.advance(sourceHeartbeatInterval);
        expect(
          await started.session.recordHeartbeat(
            grant: sourceGrant,
            requestSessionId: started.session.sessionId,
            sourceId: sourceId,
          ),
          isTrue,
        );
        clock.advance(sourceDisconnectTimeout);
        expect(
          started.session.sources.single.status,
          SourceConnectionStatus.disconnected,
        );

        expect(
          await started.session.recordHeartbeat(
            grant: sourceGrant,
            requestSessionId: started.session.sessionId,
            sourceId: sourceId,
          ),
          isTrue,
        );
        expect(started.session.sources.single.sourceId, sourceId);
        expect(
          started.session.sources.single.status,
          SourceConnectionStatus.connected,
        );
        expect(
          await started.session.recordHeartbeat(
            grant: sourceGrant,
            requestSessionId: 'wrong-session',
            sourceId: sourceId,
          ),
          isFalse,
        );
      },
    );

    test(
      'termination revokes all offers, source grants, and source state',
      () async {
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          secureTokenGenerator: tokens.generate,
        );
        final offer = started.initialPairingOffer;
        final credential = tokens.generate(32);
        final pairingGrant = started.session.authorizePairingToken(
          offer.token,
        )!;
        final requestId = tokens.generate(16);
        await started.session.requestPairing(
          grant: pairingGrant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: credential,
        );
        final paired = await started.session.approvePairingRequest(requestId);
        final sourceGrant = started.session.authorizeSourceCredential(
          credential,
        )!;

        await started.session.terminate();

        expect(started.session.isActive, isFalse);
        expect(started.session.sources, isEmpty);
        expect(started.session.authorizePairingToken(offer.token), isNull);
        expect(started.session.authorizeSourceCredential(credential), isNull);
        expect(
          await started.session.recordHeartbeat(
            grant: sourceGrant,
            requestSessionId: started.session.sessionId,
            sourceId: paired.request!.sourceId!,
          ),
          isFalse,
        );
        expect(() => started.session.createPairingOffer(), throwsStateError);
      },
    );

    test('creates unpredictable URL-safe tokens of the requested size', () {
      final first = generateSecureToken(32);
      final second = generateSecureToken(32);

      expect(first, hasLength(43));
      expect(first, matches(RegExp(r'^[A-Za-z0-9_-]+$')));
      expect(base64Url.decode('$first='), hasLength(32));
      expect(second, isNot(first));
    });
  });
}

class _ManualClock {
  Duration elapsed = Duration.zero;

  void advance(Duration duration) {
    elapsed += duration;
  }
}

class _TokenGenerator {
  int _counter = 0;

  String generate(int byteLength) {
    final seed = _counter++;
    return base64Url
        .encode(List<int>.generate(byteLength, (index) => (seed + index) % 256))
        .replaceAll('=', '');
  }
}
