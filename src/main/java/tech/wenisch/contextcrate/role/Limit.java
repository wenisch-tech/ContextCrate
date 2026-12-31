package tech.wenisch.contextcrate.role;

/** A count or size a role can cap. 0 always means unlimited. Each one is a column of {@code access_role}. */
public enum Limit {
  CRATES(Permission.CREATE_CRATES, "Crates per user", "crates"),
  MEMBERS(Permission.ADD_MEMBERS, "Additional members per crate", "additional members"),
  STORAGE_BYTES(Permission.BUILT_IN_STORAGE, "Built-in storage per user", "bytes"),
  SOURCES(null, "Sources per crate", "sources"),
  DOCUMENTS(null, "Documents per crate", "documents"),
  SCHEDULE_MINUTES(null, "Minimum time between scheduled runs (minutes)", "minutes"),
  PARALLEL_INDEXING(null, "Parallel indexing requests per user", "requests"),
  PARALLEL_ANSWERS(null, "Parallel answers and searches per user", "requests"),
  REQUESTS_PER_MINUTE(null, "Answers and searches per minute", "requests"),
  ANSWERS_PER_DAY(null, "Answers per day", "answers");

  private final Permission requires;
  private final String label;
  private final String unit;

  Limit(Permission requires, String label, String unit) { this.requires = requires; this.label = label; this.unit = unit; }

  /** The switch without which the limit has no meaning, or null. */
  public Permission requires() { return requires; }
  public String label() { return label; }
  public String unit() { return unit; }
  String column() { return "limit_" + name().toLowerCase(java.util.Locale.ROOT); }

  /** The more generous of two values: 0 (unlimited) beats every number. For an interval the shorter one, where 0 is the shortest. */
  long mostGenerous(long a, long b) {
    if (this == SCHEDULE_MINUTES) return Math.min(a, b);
    return a == 0 || b == 0 ? 0 : Math.max(a, b);
  }
}
