import 'dart:io';

import 'package:openssl3/openssl3.dart' as openssl;

import '../../capture_media/data/capture_inbox_store.dart';
import '../domain/capture_session.dart';
import 'capture_pairing_host_contract.dart';
import 'capture_session_http_service.dart';

CapturePairingHostCoordinator createCapturePairingHostCoordinator({
  CaptureInboxStore? inboxStore,
}) => _IoCapturePairingHostCoordinator(inboxStore);

class _IoCapturePairingHostCoordinator
    implements CapturePairingHostCoordinator {
  _IoCapturePairingHostCoordinator(this._inboxStore);

  final CaptureInboxStore? _inboxStore;
  CaptureSession? _session;
  CaptureSessionHost? _host;
  PairingOffer? _offer;

  @override
  String? get bindAddress => _host?.bindAddress;

  @override
  String? get certificateSha256 => _host?.certificateSha256;

  @override
  PairingOffer? get currentOffer => _offer;

  @override
  bool get isRunning => _host != null && _session?.isActive == true;

  @override
  List<SourceSnapshot> get sources => _session?.sources ?? const [];

  @override
  List<PairingRequestSnapshot> get pendingPairingRequests =>
      _session?.pendingPairingRequests ?? const [];

  @override
  int? get port => _host?.port;

  @override
  Future<void> start({required String ipv4Address}) async {
    if (isRunning) throw StateError('A capture pairing session is active.');
    final started = CaptureSession.start();
    CaptureSessionHost? host;
    try {
      host = await CaptureSessionHost.bind(
        session: started.session,
        ipv4Address: ipv4Address,
        captureInboxStore: _inboxStore,
      );
    } on ArgumentError catch (error) {
      throw CapturePairingHostException(
        'Select a specific Wi-Fi IPv4 address.',
        error,
      );
    } on StateError catch (error) {
      throw CapturePairingHostException(
        'The local HTTPS listener could not start.',
        error,
      );
    } on IOException catch (error) {
      throw CapturePairingHostException(
        'The selected Wi-Fi address is not available.',
        error,
      );
    } on openssl.OpenSSLException catch (error) {
      throw CapturePairingHostException(
        'The local HTTPS identity could not be created.',
        error,
      );
    } finally {
      if (host == null) await started.session.terminate();
    }
    _session = started.session;
    _host = host;
    _offer = started.initialPairingOffer;
  }

  @override
  PairingOffer createNextOffer() {
    final session = _session;
    if (!isRunning || session == null) {
      throw StateError('No capture pairing session is active.');
    }
    if (pendingPairingRequests.isNotEmpty) {
      throw StateError('Resolve the pending request before creating an offer.');
    }
    final offer = session.createPairingOffer();
    _offer = offer;
    return offer;
  }

  @override
  Future<PairingRequestOutcome> approve(String requestId) async {
    final session = _session;
    if (!isRunning || session == null) {
      throw StateError('No capture pairing session is active.');
    }
    return session.approvePairingRequest(requestId);
  }

  @override
  Future<PairingRequestOutcome> reject(String requestId) async {
    final session = _session;
    if (!isRunning || session == null) {
      throw StateError('No capture pairing session is active.');
    }
    return session.rejectPairingRequest(requestId);
  }

  @override
  Future<void> close() async {
    final host = _host;
    _host = null;
    _session = null;
    _offer = null;
    await host?.close();
  }
}
