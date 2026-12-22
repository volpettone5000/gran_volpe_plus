import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/local_https_transport.dart';
import 'package:gran_volpe_plus/features/capture_connection/data/openssl_tls_identity.dart';

void main() {
  group('Local HTTPS transport', () {
    test('certificate SAN is generated for the requested IPv4 address', () {
      final identity = generateOpenSslTlsIdentity(
        InternetAddress('192.0.2.37'),
      );
      addTearDown(identity.clearPrivateKey);

      expect(identity.subjectAltNameText, contains('IP Address:192.0.2.37'));
      expect(identity.fingerprintSha256, matches(RegExp(r'^[0-9a-f]{64}$')));
    });

    test(
      'binds only the requested address and requires authorization',
      () async {
        var handlerCalls = 0;
        LocalTransportRequest? receivedRequest;
        final server = await bindLocalHttps(
          ipv4Address: InternetAddress.loopbackIPv4.address,
          authorizer: (context) async =>
              context.authorizationHeader == 'Bearer test-credential'
              ? const LocalRequestAuthorization.allow()
              : const LocalRequestAuthorization.deny(),
          handler: (request) async {
            handlerCalls++;
            receivedRequest = request;
            return LocalTransportResponse(
              statusCode: HttpStatus.ok,
              headers: const {'content-type': 'text/plain'},
              body: 'ok'.codeUnits,
            );
          },
        );
        addTearDown(server.close);

        expect(server.bindAddress, InternetAddress.loopbackIPv4.address);
        expect(server.certificateSanIps, [server.bindAddress]);
        expect(server.certificateSha256, matches(RegExp(r'^[0-9a-f]{64}$')));

        final client = connectLocalHttps(
          ipv4Address: server.bindAddress,
          port: server.port,
          certificateSha256: server.certificateSha256,
        );
        addTearDown(client.close);

        final unauthorized = await client.send(
          method: 'POST',
          path: '/test',
          body: 'not forwarded'.codeUnits,
        );
        expect(unauthorized.statusCode, HttpStatus.unauthorized);
        expect(handlerCalls, 0);

        final authorized = await client.send(
          method: 'POST',
          path: '/test',
          headers: const {'authorization': 'Bearer test-credential'},
          body: 'payload'.codeUnits,
        );
        expect(authorized.statusCode, HttpStatus.ok);
        expect(String.fromCharCodes(authorized.body), 'ok');
        expect(handlerCalls, 1);
        expect(receivedRequest?.headers.containsKey('authorization'), isFalse);
        expect(String.fromCharCodes(receivedRequest!.body), 'payload');
      },
    );

    test('rejects a client certificate fingerprint mismatch', () async {
      final server = await bindLocalHttps(
        ipv4Address: InternetAddress.loopbackIPv4.address,
        authorizer: (_) async => const LocalRequestAuthorization.allow(),
        handler: (_) async => LocalTransportResponse(
          statusCode: HttpStatus.ok,
          headers: const {},
          body: const [],
        ),
      );
      addTearDown(server.close);
      final wrongFingerprint = server.certificateSha256.replaceFirst(
        RegExp(r'[0-9a-f]'),
        server.certificateSha256.startsWith('0') ? '1' : '0',
      );
      final client = connectLocalHttps(
        ipv4Address: server.bindAddress,
        port: server.port,
        certificateSha256: wrongFingerprint,
      );
      addTearDown(client.close);

      await expectLater(
        client.send(method: 'GET', path: '/test'),
        throwsA(anything),
      );
    });

    test(
      'a heartbeat timeout aborts its pending request and client can retry',
      () async {
        final firstRequestStarted = Completer<void>();
        final releaseFirstRequest = Completer<void>();
        var requestsReceived = 0;
        final server = await bindLocalHttps(
          ipv4Address: InternetAddress.loopbackIPv4.address,
          authorizer: (_) async => const LocalRequestAuthorization.allow(),
          handler: (_) async {
            requestsReceived++;
            if (requestsReceived == 1) {
              firstRequestStarted.complete();
              await releaseFirstRequest.future;
            }
            return LocalTransportResponse(
              statusCode: HttpStatus.ok,
              headers: const {},
              body: 'ok'.codeUnits,
            );
          },
        );
        addTearDown(server.close);
        final client = connectLocalHttps(
          ipv4Address: server.bindAddress,
          port: server.port,
          certificateSha256: server.certificateSha256,
        );
        addTearDown(client.close);

        final timedOutRequest = client.send(
          method: 'POST',
          path: '/heartbeat',
          timeout: const Duration(seconds: 1),
        );
        await firstRequestStarted.future.timeout(const Duration(seconds: 5));
        await expectLater(
          timedOutRequest,
          throwsA(isA<LocalHttpsTransportException>()),
        );
        releaseFirstRequest.complete();

        final retry = await client.send(
          method: 'POST',
          path: '/heartbeat',
          timeout: const Duration(seconds: 2),
        );
        expect(retry.statusCode, HttpStatus.ok);
        expect(requestsReceived, 2);
      },
    );

    test('does not allow binding to all interfaces', () async {
      await expectLater(
        bindLocalHttps(
          ipv4Address: InternetAddress.anyIPv4.address,
          authorizer: (_) async => const LocalRequestAuthorization.allow(),
          handler: (_) async => LocalTransportResponse(
            statusCode: HttpStatus.ok,
            headers: const {},
            body: const [],
          ),
        ),
        throwsArgumentError,
      );
    });
  });
}
