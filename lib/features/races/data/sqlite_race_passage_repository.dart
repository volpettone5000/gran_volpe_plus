import '../domain/race_passage.dart';
import '../domain/race_passage_repository.dart';
import 'race_passage_local_data_source.dart';

class SqliteRacePassageRepository implements RacePassageRepository {
  const SqliteRacePassageRepository(this._dataSource);

  final RacePassageLocalDataSource _dataSource;

  @override
  Future<List<RacePassage>> getPassages(int raceId, {int? limit}) {
    return _dataSource.getPassages(raceId, limit: limit);
  }

  @override
  Future<RacePassage> recordPassage({
    required int raceId,
    required String bibNumber,
    required DateTime capturedAt,
    RacePassageSource source = RacePassageSource.manual,
  }) {
    return _dataSource.recordPassage(
      raceId: raceId,
      bibNumber: bibNumber,
      capturedAt: capturedAt,
      source: source,
    );
  }

  @override
  Future<RacePassage> correctPassage({
    required int passageId,
    required DateTime correctedRecordedAt,
    String? reason,
  }) {
    return _dataSource.correctPassage(
      passageId: passageId,
      correctedRecordedAt: correctedRecordedAt,
      reason: reason,
    );
  }

  @override
  Future<RacePassage> reassignPassage({
    required int passageId,
    required String newBibNumber,
  }) {
    return _dataSource.reassignPassage(
      passageId: passageId,
      newBibNumber: newBibNumber,
    );
  }

  @override
  Future<List<RacePassageCorrection>> getCorrectionHistory(int passageId) {
    return _dataSource.getCorrectionHistory(passageId);
  }

  @override
  Future<List<RacePassageAttributionCorrection>>
  getAttributionCorrectionHistory(int passageId) {
    return _dataSource.getAttributionCorrectionHistory(passageId);
  }

  @override
  Future<RacePassage> cancelPassage({required int passageId, String? reason}) {
    return _dataSource.cancelPassage(passageId: passageId, reason: reason);
  }

  @override
  Future<int> countActivePassages(int raceId) {
    return _dataSource.countActivePassages(raceId);
  }
}
