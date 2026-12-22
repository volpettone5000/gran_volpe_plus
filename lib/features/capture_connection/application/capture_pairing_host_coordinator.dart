import 'capture_pairing_host_contract.dart';
import 'capture_pairing_host_coordinator_stub.dart'
    if (dart.library.io) 'capture_pairing_host_coordinator_io.dart'
    as platform;

export 'capture_pairing_host_contract.dart';

CapturePairingHostCoordinator createCapturePairingHostCoordinator() =>
    platform.createCapturePairingHostCoordinator();
