import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/domain/capture_session.dart';

void main() {
  group('Host-approved pairing', () {
    test('a pairing request remains pending until approved', () async {
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
      );
      final requestId = tokens.generate(16);
      final sourceCredential = tokens.generate(32);
      final pairingGrant = started.session.authorizePairingToken(
        started.initialPairingOffer.token,
      )!;

      final request = await started.session.requestPairing(
        grant: pairingGrant,
        requestSessionId: started.session.sessionId,
        requestId: requestId,
        sourceCredential: sourceCredential,
      );

      expect(request.failure, isNull);
      expect(request.request!.status, PairingRequestStatus.pending);
      expect(started.session.sources, isEmpty);
      expect(
        started.session.authorizeSourceCredential(sourceCredential),
        isNull,
      );
      expect(
        request.request!.comparisonCode,
        pairingComparisonCode(
          sessionId: started.session.sessionId,
          pairingToken: started.initialPairingOffer.token,
          requestId: requestId,
        ),
      );
      expect(started.session.pendingPairingRequests, hasLength(1));
    });

    test(
      'approval creates a source and enables its heartbeat credential',
      () async {
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          secureTokenGenerator: tokens.generate,
        );
        final requestId = tokens.generate(16);
        final sourceCredential = tokens.generate(32);
        final pairingGrant = started.session.authorizePairingToken(
          started.initialPairingOffer.token,
        )!;
        await started.session.requestPairing(
          grant: pairingGrant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: sourceCredential,
        );

        final approved = await started.session.approvePairingRequest(requestId);

        expect(approved.failure, isNull);
        expect(approved.request!.status, PairingRequestStatus.approved);
        expect(started.session.sources, hasLength(1));
        expect(
          started.session.sources.single.status,
          SourceConnectionStatus.awaitingHeartbeat,
        );
        expect(
          started.session.authorizeSourceCredential(sourceCredential),
          isNotNull,
        );
        expect(started.session.pendingPairingRequests, isEmpty);
      },
    );

    test(
      'rejection never authorizes heartbeat and consumes the offer',
      () async {
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          secureTokenGenerator: tokens.generate,
        );
        final requestId = tokens.generate(16);
        final sourceCredential = tokens.generate(32);
        final pairingGrant = started.session.authorizePairingToken(
          started.initialPairingOffer.token,
        )!;
        await started.session.requestPairing(
          grant: pairingGrant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: sourceCredential,
        );

        final rejected = await started.session.rejectPairingRequest(requestId);
        final retried = await started.session.requestPairing(
          grant: pairingGrant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: sourceCredential,
        );

        expect(rejected.request!.status, PairingRequestStatus.rejected);
        expect(started.session.sources, isEmpty);
        expect(
          started.session.authorizeSourceCredential(sourceCredential),
          isNull,
        );
        expect(retried.request!.status, PairingRequestStatus.rejected);
      },
    );

    test(
      'an identical request retry is idempotent but another request is not',
      () async {
        final tokens = _TokenGenerator();
        final started = CaptureSession.start(
          secureTokenGenerator: tokens.generate,
        );
        final requestId = tokens.generate(16);
        final sourceCredential = tokens.generate(32);
        final grant = started.session.authorizePairingToken(
          started.initialPairingOffer.token,
        )!;
        final first = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: sourceCredential,
        );
        final retry = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: sourceCredential,
        );
        final conflicting = await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: tokens.generate(16),
          sourceCredential: tokens.generate(32),
        );

        expect(first.request!.status, PairingRequestStatus.pending);
        expect(retry.request!.status, PairingRequestStatus.pending);
        expect(conflicting.failure, PairingFailure.pairingAlreadyUsed);
        expect(started.session.pendingPairingRequests, hasLength(1));
      },
    );

    test('pending requests expire after one minute', () async {
      final clock = _ManualClock();
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
        elapsed: () => clock.elapsed,
      );
      final requestId = tokens.generate(16);
      final sourceCredential = tokens.generate(32);
      final pairingGrant = started.session.authorizePairingToken(
        started.initialPairingOffer.token,
      )!;
      await started.session.requestPairing(
        grant: pairingGrant,
        requestSessionId: started.session.sessionId,
        requestId: requestId,
        sourceCredential: sourceCredential,
      );

      clock.advance(pairingRequestLifetime);
      final statusGrant = started.session.authorizePairingStatus(
        sourceCredential,
      )!;
      final expiredStatus = await started.session.pairingStatus(
        grant: statusGrant,
        requestSessionId: started.session.sessionId,
        requestId: requestId,
      );
      final approved = await started.session.approvePairingRequest(requestId);

      expect(expiredStatus.request!.status, PairingRequestStatus.expired);
      expect(approved.failure, PairingFailure.pairingRequestExpired);
      expect(started.session.pendingPairingRequests, isEmpty);
      expect(started.session.sources, isEmpty);
    });

    test('each client request can be individually approved', () async {
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
      );

      Future<String> createApprovedSource() async {
        final offer = started.session.createPairingOffer();
        final requestId = tokens.generate(16);
        final grant = started.session.authorizePairingToken(offer.token)!;
        await started.session.requestPairing(
          grant: grant,
          requestSessionId: started.session.sessionId,
          requestId: requestId,
          sourceCredential: tokens.generate(32),
        );
        final outcome = await started.session.approvePairingRequest(requestId);
        return outcome.request!.sourceId!;
      }

      final sourceIds = {
        await createApprovedSource(),
        await createApprovedSource(),
      };

      expect(sourceIds, hasLength(2));
      expect(started.session.sources, hasLength(2));
    });

    test('approval and rejection cannot both decide one request', () async {
      final tokens = _TokenGenerator();
      final started = CaptureSession.start(
        secureTokenGenerator: tokens.generate,
      );
      final requestId = tokens.generate(16);
      final grant = started.session.authorizePairingToken(
        started.initialPairingOffer.token,
      )!;
      await started.session.requestPairing(
        grant: grant,
        requestSessionId: started.session.sessionId,
        requestId: requestId,
        sourceCredential: tokens.generate(32),
      );

      final decisions = await Future.wait([
        started.session.approvePairingRequest(requestId),
        started.session.rejectPairingRequest(requestId),
      ]);

      expect(
        decisions.where((decision) => decision.failure == null),
        hasLength(1),
      );
      expect(started.session.sources.length, lessThanOrEqualTo(1));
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
    return generateSecureTokenForTest(byteLength, seed);
  }
}

String generateSecureTokenForTest(int byteLength, int seed) {
  final bytes = List<int>.generate(byteLength, (index) => (seed + index) % 256);
  return base64Url.encode(bytes).replaceAll('=', '');
}
