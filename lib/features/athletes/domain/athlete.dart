class Athlete {
  const Athlete({
    required this.id,
    required this.firstName,
    required this.lastName,
    required this.createdAt,
    required this.archivedAt,
    this.birthYear,
    this.team,
  });

  final int id;
  final String firstName;
  final String lastName;
  final DateTime createdAt;
  final DateTime? archivedAt;
  final int? birthYear;
  final String? team;

  String get fullName => '$firstName $lastName';
  bool get isArchived => archivedAt != null;
}
