import '../domain/capture_session.dart';

abstract interface class CapturePairingHostCoordinator {
  bool get isRunning;
  String? get bindAddress;
  int? get port;
  String? get certificateSha256;
  PairingOffer? get currentOffer;
  List<SourceSnapshot> get sources;
  List<PairingRequestSnapshot> get pendingPairingRequests;

  Future<void> start({required String ipv4Address});
  PairingOffer createNextOffer();
  Future<PairingRequestOutcome> approve(String requestId);
  Future<PairingRequestOutcome> reject(String requestId);
  Future<void> close();
}

class UnsupportedCapturePairingHost implements Exception {
  const UnsupportedCapturePairingHost();

  @override
  String toString() => 'Local HTTPS hosting is not supported on this platform.';
}

class CapturePairingHostException implements Exception {
  const CapturePairingHostException(this.message, this.cause);

  final String message;
  final Object cause;

  @override
  String toString() => '$message (${cause.runtimeType})';
}
