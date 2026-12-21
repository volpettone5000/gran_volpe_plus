import 'race_passage.dart';

class UnregisteredBibNumberException implements Exception {
  const UnregisteredBibNumberException(this.bibNumber);

  final String bibNumber;

  @override
  String toString() => 'Il pettorale $bibNumber non è iscritto a questa gara.';
}

abstract interface class RacePassageRepository {
  Future<List<RacePassage>> getPassages(int raceId, {int? limit});

  Future<RacePassage> recordPassage({
    required int raceId,
    required String bibNumber,
    required DateTime capturedAt,
    RacePassageSource source = RacePassageSource.manual,
  });

  Future<RacePassage> correctPassage({
    required int passageId,
    required DateTime correctedRecordedAt,
    String? reason,
  });

  Future<RacePassage> reassignPassage({
    required int passageId,
    required String newBibNumber,
  });

  Future<List<RacePassageCorrection>> getCorrectionHistory(int passageId);

  Future<List<RacePassageAttributionCorrection>>
  getAttributionCorrectionHistory(int passageId);

  Future<RacePassage> cancelPassage({required int passageId, String? reason});

  Future<int> countActivePassages(int raceId);
}
