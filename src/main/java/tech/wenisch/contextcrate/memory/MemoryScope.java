package tech.wenisch.contextcrate.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Which entries of a memory crate belong together. With sessions on, a scope is one session id (the empty id is
 * the entries without a session); with sessions off, the whole crate is one scope with the empty id.
 */
final class MemoryScope {
  static final String ENTRY_FILTER = "crate_id = ? and current_version and identity_uri like 'memory://%'";

  private MemoryScope() {}

  /** The scope key under which summaries are stored. */
  static String key(boolean sessionsOn, String sessionId) {
    return sessionsOn && sessionId != null ? sessionId : "";
  }

  /** A where clause (without "where") and its arguments for the entries of one scope. */
  static Filter filter(UUID crateId, boolean sessionsOn, String scope) {
    List<Object> args = new ArrayList<>();
    args.add(crateId);
    String sql = ENTRY_FILTER;
    if (sessionsOn) {
      if (scope == null || scope.isEmpty()) sql += " and (memory_session_id is null or memory_session_id = '')";
      else {
        sql += " and memory_session_id = ?";
        args.add(scope);
      }
    }
    return new Filter(sql, args);
  }

  record Filter(String sql, List<Object> args) {
    Filter and(String more, Object... extra) {
      List<Object> all = new ArrayList<>(args);
      all.addAll(List.of(extra));
      return new Filter(sql + " and " + more, all);
    }

    Object[] array() {
      return args.toArray();
    }
  }
}
