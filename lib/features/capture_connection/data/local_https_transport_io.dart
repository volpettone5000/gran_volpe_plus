import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'package:openssl3/evp.dart' as evp;

import 'local_https_transport_contract.dart';
import 'openssl_tls_identity.dart';

const _maximumMessageBytes = 1024 * 1024;
const _bodyTooLargeStatus = HttpStatus.requestEntityTooLarge;

Future<LocalHttpsServer> bindLocalHttps({
  required String ipv4Address,
  required LocalRequestAuthorizer authorizer,
  required LocalRequestHandler handler,
  LocalStreamingRequestHandler? streamingHandler,
  int maximumStreamingRequestBytes = 64 * 1024 * 1024,
  int maximumConcurrentStreamingRequests = 2,
  Duration streamingIdleTimeout = localHttpsUploadIdleTimeout,
}) async {
  if (maximumStreamingRequestBytes <= 0) {
    throw ArgumentError.value(
      maximumStreamingRequestBytes,
      'maximumStreamingRequestBytes',
      'Must be positive.',
    );
  }
  if (maximumConcurrentStreamingRequests <= 0) {
    throw ArgumentError.value(
      maximumConcurrentStreamingRequests,
      'maximumConcurrentStreamingRequests',
      'Must be positive.',
    );
  }
  if (streamingIdleTimeout <= Duration.zero) {
    throw ArgumentError.value(
      streamingIdleTimeout,
      'streamingIdleTimeout',
      'Must be greater than zero.',
    );
  }
  final address = InternetAddress.tryParse(ipv4Address);
  if (address == null ||
      address.type != InternetAddressType.IPv4 ||
      address.address == InternetAddress.anyIPv4.address) {
    throw ArgumentError.value(
      ipv4Address,
      'ipv4Address',
      'A specific IPv4 address must be selected.',
    );
  }

  final identity = generateOpenSslTlsIdentity(address);
  final context = SecurityContext(withTrustedRoots: false);
  try {
    context
      ..useCertificateChainBytes(identity.certificatePem)
      ..usePrivateKeyBytes(identity.privateKeyPem);
  } finally {
    identity.clearPrivateKey();
  }

  final server = await HttpServer.bindSecure(address, 0, context);
  if (server.address.address != address.address) {
    await server.close(force: true);
    throw StateError('HTTPS listener bound to an unexpected interface.');
  }

  return _IoLocalHttpsServer(
    server: server,
    authorizer: authorizer,
    handler: handler,
    streamingHandler: streamingHandler,
    maximumStreamingRequestBytes: maximumStreamingRequestBytes,
    maximumConcurrentStreamingRequests: maximumConcurrentStreamingRequests,
    streamingIdleTimeout: streamingIdleTimeout,
    fingerprint: identity.fingerprintSha256,
    sanIps: _extractSanIps(identity.subjectAltNameText),
  );
}

LocalHttpsClient connectLocalHttps({
  required String ipv4Address,
  required int port,
  required String certificateSha256,
}) {
  final address = InternetAddress.tryParse(ipv4Address);
  if (address == null ||
      address.type != InternetAddressType.IPv4 ||
      address.address == InternetAddress.anyIPv4.address) {
    throw ArgumentError.value(
      ipv4Address,
      'ipv4Address',
      'A specific IPv4 address is required.',
    );
  }
  if (port < 1 || port > 65535) {
    throw RangeError.range(port, 1, 65535, 'port');
  }
  final expectedFingerprint = _parseFingerprint(certificateSha256);

  final client = HttpClient(context: SecurityContext(withTrustedRoots: false))
    ..connectionTimeout = localHttpsRequestTimeout
    ..badCertificateCallback = (certificate, host, actualPort) {
      if (host != address.address || actualPort != port) return false;
      return _constantTimeEquals(
        Uint8List.fromList(evp.Digest.sha256.hash(certificate.der)),
        expectedFingerprint,
      );
    };
  return _IoLocalHttpsClient(
    client: client,
    address: address.address,
    port: port,
  );
}

class _IoLocalHttpsServer implements LocalHttpsServer {
  _IoLocalHttpsServer({
    required this.server,
    required this.authorizer,
    required this.handler,
    required this.streamingHandler,
    required this.maximumStreamingRequestBytes,
    required this.maximumConcurrentStreamingRequests,
    required this.streamingIdleTimeout,
    required this.fingerprint,
    required this.sanIps,
  }) {
    _requests = server.listen((request) {
      unawaited(_handleRequest(request));
    });
  }

  final HttpServer server;
  final LocalRequestAuthorizer authorizer;
  final LocalRequestHandler handler;
  final LocalStreamingRequestHandler? streamingHandler;
  final int maximumStreamingRequestBytes;
  final int maximumConcurrentStreamingRequests;
  final Duration streamingIdleTimeout;
  final String fingerprint;
  final List<String> sanIps;
  late final StreamSubscription<HttpRequest> _requests;
  bool _closed = false;
  int _activeStreamingRequests = 0;

  @override
  String get bindAddress => server.address.address;

  @override
  int get port => server.port;

  @override
  String get certificateSha256 => fingerprint;

  @override
  List<String> get certificateSanIps => List.unmodifiable(sanIps);

  Future<void> _handleRequest(HttpRequest request) async {
    var responseStarted = false;
    try {
      final headers = _requestHeaders(request.headers);
      final contentLength = request.contentLength < 0
          ? null
          : request.contentLength;
      final authorization = await authorizer(
        LocalTransportRequestContext(
          method: request.method,
          path: request.uri.path,
          authorizationHeader: request.headers.value(
            HttpHeaders.authorizationHeader,
          ),
          headers: headers,
          contentLength: contentLength,
        ),
      );
      if (!authorization.allowed) {
        responseStarted = true;
        request.response.statusCode = authorization.statusCode;
        await request.response.close();
        return;
      }
      if (authorization.streamBody) {
        if (_activeStreamingRequests >= maximumConcurrentStreamingRequests) {
          responseStarted = true;
          request.response.statusCode = HttpStatus.serviceUnavailable;
          await request.response.close();
          return;
        }
        final streamHandler = streamingHandler;
        if (streamHandler == null) {
          responseStarted = true;
          request.response.statusCode = HttpStatus.serviceUnavailable;
          await request.response.close();
          return;
        }
        if (contentLength != null &&
            contentLength > maximumStreamingRequestBytes) {
          responseStarted = true;
          request.response.statusCode = _bodyTooLargeStatus;
          await request.response.close();
          return;
        }
        _activeStreamingRequests++;
        try {
          final response = await streamHandler(
            LocalTransportStreamRequest(
              method: request.method,
              path: request.uri.path,
              headers: _requestHeaders(
                request.headers,
                includeAuthorization: false,
              ),
              contentLength: contentLength,
              body: request.timeout(streamingIdleTimeout),
              authorizationContext: authorization.context,
            ),
          );
          responseStarted = true;
          _writeResponse(request.response, response);
          await request.response.close();
        } finally {
          _activeStreamingRequests--;
        }
        return;
      }
      final body = await _readBounded(request);
      if (body == null) {
        responseStarted = true;
        request.response.statusCode = _bodyTooLargeStatus;
        await request.response.close();
        return;
      }
      final response = await handler(
        LocalTransportRequest(
          method: request.method,
          path: request.uri.path,
          headers: _requestHeaders(
            request.headers,
            includeAuthorization: false,
          ),
          body: body,
          authorizationContext: authorization.context,
        ),
      );
      if (response.body.length > _maximumMessageBytes) {
        responseStarted = true;
        request.response
          ..statusCode = HttpStatus.internalServerError
          ..headers.contentType = ContentType.text;
        request.response.write('Response too large.');
        await request.response.close();
        return;
      }
      responseStarted = true;
      _writeResponse(request.response, response);
      await request.response.close();
    } on Exception {
      if (!responseStarted) {
        request.response
          ..statusCode = HttpStatus.internalServerError
          ..headers.contentType = ContentType.text;
        request.response.write('Request failed.');
        await request.response.close();
      } else {
        await request.response.close();
      }
    }
  }

  @override
  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    await _requests.cancel();
    await server.close(force: true);
  }
}

Map<String, String> _requestHeaders(
  HttpHeaders headers, {
  bool includeAuthorization = true,
}) {
  final values = <String, String>{};
  headers.forEach((name, entries) {
    if (includeAuthorization ||
        name.toLowerCase() != HttpHeaders.authorizationHeader) {
      values[name] = entries.join(',');
    }
  });
  return values;
}

void _writeResponse(HttpResponse target, LocalTransportResponse response) {
  target.statusCode = response.statusCode;
  response.headers.forEach(target.headers.set);
  target.add(response.body);
}

class _IoLocalHttpsClient implements LocalHttpsClient {
  _IoLocalHttpsClient({
    required this.client,
    required this.address,
    required this.port,
  });

  final HttpClient client;
  final String address;
  final int port;
  bool _closed = false;

  @override
  Future<LocalTransportResponse> send({
    required String method,
    required String path,
    Map<String, String> headers = const {},
    List<int> body = const [],
    Duration? timeout,
  }) async {
    if (_closed) throw StateError('HTTPS client is closed.');
    if (!path.startsWith('/') || path.startsWith('//')) {
      throw ArgumentError.value(path, 'path', 'An absolute path is required.');
    }
    if (body.length > _maximumMessageBytes) {
      throw ArgumentError.value(
        body.length,
        'body',
        'Request body is too large.',
      );
    }

    final requestTimeout = timeout ?? localHttpsRequestTimeout;
    if (requestTimeout <= Duration.zero) {
      throw ArgumentError.value(
        requestTimeout,
        'timeout',
        'Must be greater than zero.',
      );
    }
    final stopwatch = Stopwatch()..start();
    Duration remainingTime() {
      final remaining = requestTimeout - stopwatch.elapsed;
      if (remaining <= Duration.zero) {
        throw TimeoutException('The local HTTPS request timed out.');
      }
      return remaining;
    }

    HttpClientRequest? request;
    try {
      client.connectionTimeout = requestTimeout;
      request = await client.openUrl(
        method,
        Uri(scheme: 'https', host: address, port: port, path: path),
      );
      headers.forEach(request.headers.set);
      request.add(body);
      final response = await request.close().timeout(remainingTime());
      final responseBody = await _readBounded(response)
          .timeout(remainingTime());
      if (responseBody == null) {
        throw const FormatException('HTTPS response body is too large.');
      }
      final responseHeaders = <String, String>{};
      response.headers.forEach((name, values) {
        responseHeaders[name] = values.join(',');
      });
      return LocalTransportResponse(
        statusCode: response.statusCode,
        headers: responseHeaders,
        body: responseBody,
      );
    } on TimeoutException catch (error) {
      request?.abort(error);
      throw LocalHttpsTransportException(
        'The local HTTPS request timed out.',
        error,
      );
    } on IOException catch (error) {
      throw LocalHttpsTransportException(
        'The local HTTPS host could not be reached or verified.',
        error,
      );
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
  }) async {
    if (_closed) throw StateError('HTTPS client is closed.');
    if (!path.startsWith('/') || path.startsWith('//')) {
      throw ArgumentError.value(path, 'path', 'An absolute path is required.');
    }
    if (contentLength <= 0) {
      throw ArgumentError.value(
        contentLength,
        'contentLength',
        'Must be positive.',
      );
    }

    final requestTimeout = timeout ?? localHttpsUploadTimeout;
    if (requestTimeout <= Duration.zero) {
      throw ArgumentError.value(requestTimeout, 'timeout', 'Must be positive.');
    }
    HttpClientRequest? request;
    Timer? timeoutTimer;
    var timedOut = false;
    var cancelled = false;
    cancellation?.then((_) {
      cancelled = true;
      request?.abort(const LocalHttpsRequestCancelled());
    });
    try {
      client.connectionTimeout = requestTimeout;
      timeoutTimer = Timer(requestTimeout, () {
        timedOut = true;
        request?.abort(TimeoutException('The local HTTPS upload timed out.'));
      });
      request = await client.openUrl(
        method,
        Uri(scheme: 'https', host: address, port: port, path: path),
      );
      if (cancelled) {
        request.abort(const LocalHttpsRequestCancelled());
        throw const LocalHttpsRequestCancelled();
      }
      request.contentLength = contentLength;
      headers.forEach(request.headers.set);

      await request.addStream(body);
      if (cancelled) throw const LocalHttpsRequestCancelled();
      final response = await request.close();
      final responseBody = await _readBounded(response);
      if (responseBody == null) {
        throw const FormatException('HTTPS response body is too large.');
      }
      final responseHeaders = <String, String>{};
      response.headers.forEach((name, values) {
        responseHeaders[name] = values.join(',');
      });
      return LocalTransportResponse(
        statusCode: response.statusCode,
        headers: responseHeaders,
        body: responseBody,
      );
    } on Object catch (error) {
      if (cancelled) throw const LocalHttpsRequestCancelled();
      if (timedOut) {
        throw LocalHttpsTransportException(
          'The local HTTPS upload timed out.',
          TimeoutException('The local HTTPS upload timed out.'),
        );
      }
      if (error is LocalHttpsRequestCancelled) rethrow;
      if (error is IOException) {
        throw LocalHttpsTransportException(
          'The local HTTPS host could not be reached or verified.',
          error,
        );
      }
      rethrow;
    } finally {
      timeoutTimer?.cancel();
    }
  }

  @override
  void close() {
    if (_closed) return;
    _closed = true;
    client.close(force: true);
  }
}

Future<List<int>?> _readBounded(Stream<List<int>> stream) async {
  final bytes = BytesBuilder(copy: false);
  var total = 0;
  await for (final chunk in stream) {
    total += chunk.length;
    if (total > _maximumMessageBytes) return null;
    bytes.add(chunk);
  }
  return bytes.takeBytes();
}

Uint8List _parseFingerprint(String fingerprint) {
  final normalized = fingerprint.replaceAll(':', '').toLowerCase();
  if (!RegExp(r'^[0-9a-f]{64}$').hasMatch(normalized)) {
    throw ArgumentError.value(
      fingerprint,
      'certificateSha256',
      'Expected a SHA-256 certificate fingerprint.',
    );
  }
  return Uint8List.fromList(
    List<int>.generate(
      32,
      (index) =>
          int.parse(normalized.substring(index * 2, index * 2 + 2), radix: 16),
    ),
  );
}

List<String> _extractSanIps(String sanText) {
  final matches = RegExp(r'IP Address:([0-9.]+)').allMatches(sanText);
  return matches.map((match) => match.group(1)!).toList(growable: false);
}

bool _constantTimeEquals(List<int> left, List<int> right) {
  if (left.length != right.length) return false;
  var difference = 0;
  for (var index = 0; index < left.length; index++) {
    difference |= left[index] ^ right[index];
  }
  return difference == 0;
}
