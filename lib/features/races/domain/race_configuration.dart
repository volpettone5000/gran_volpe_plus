enum RaceType { singleLap, circuit }

enum RaceMode { distance, duration }

enum CaptureMode {
  smartphoneMainCamera,
  secondSmartphoneWifi,
  externalWifiCamera,
}

class RaceConfiguration {
  const RaceConfiguration({
    required this.name,
    required this.date,
    required this.type,
    required this.distanceKm,
    required this.mode,
    required this.durationHours,
    required this.captureMode,
  });

  final String name;
  final DateTime? date;
  final RaceType type;
  final double distanceKm;
  final RaceMode mode;
  final int? durationHours;
  final CaptureMode captureMode;
}
