import '../../capture_media/data/capture_inbox_store.dart';
import '../domain/capture_session.dart';
import 'capture_pairing_host_contract.dart';

CapturePairingHostCoordinator createCapturePairingHostCoordinator({
  CaptureInboxStore? inboxStore,
}) => _StubCapturePairingHostCoordinator();

class _StubCapturePairingHostCoordinator
    implements CapturePairingHostCoordinator {
  @override
  String? get bindAddress => null;

  @override
  String? get certificateSha256 => null;

  @override
  PairingOffer? get currentOffer => null;

  @override
  bool get isRunning => false;

  @override
  List<PairingRequestSnapshot> get pendingPairingRequests => const [];

  @override
  List<SourceSnapshot> get sources => const [];

  @override
  int? get port => null;

  @override
  Future<PairingRequestOutcome> approve(String requestId) =>
      Future.error(const UnsupportedCapturePairingHost());

  @override
  Future<void> close() async {}

  @override
  PairingOffer createNextOffer() {
    throw const UnsupportedCapturePairingHost();
  }

  @override
  Future<PairingRequestOutcome> reject(String requestId) =>
      Future.error(const UnsupportedCapturePairingHost());

  @override
  Future<void> start({required String ipv4Address}) =>
      Future.error(const UnsupportedCapturePairingHost());
}
