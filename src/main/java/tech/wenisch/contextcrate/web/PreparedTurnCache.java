package tech.wenisch.contextcrate.web;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.LongSupplier;
import tech.wenisch.contextcrate.answer.AnswerService;
import tech.wenisch.contextcrate.storage.Hashing;

/**
 * Keeps the retrieval result of a question for a few minutes, so an agent that calls tools in a loop retrieves once per question
 * instead of once per round trip. Every request of such a loop carries the same last user message, and retrieval can be several
 * model calls (query rewriting, grading, compression), which would otherwise be repeated for each tool result.
 *
 * <p>The key holds the crate, the caller and a digest of the question and history, so one caller never receives another's entry,
 * and a lookup happens only after the caller's access to the crate was checked. Entries are bounded in number and age; a changed
 * index shows in a question's sources at the latest after {@link #TTL}.
 */
final class PreparedTurnCache {
  static final Duration TTL = Duration.ofMinutes(10);
  static final int MAX_ENTRIES = 256;

  private record Cached(AnswerService.Prepared prepared, long expiresAtNanos) {}

  private final LongSupplier nanoTime;
  private final Map<String, Cached> entries = new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
      return size() > MAX_ENTRIES;
    }
  };

  PreparedTurnCache() {
    this(System::nanoTime);
  }

  PreparedTurnCache(LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
  }

  /** The cached retrieval for this question, or the result of {@code prepare}, which is then cached. */
  AnswerService.Prepared getOrPrepare(
      UUID crateId, String actor, AnswerService.Request request, Callable<AnswerService.Prepared> prepare)
      throws Exception {
    String key = key(crateId, actor, request);
    synchronized (entries) {
      Cached hit = entries.get(key);
      if (hit != null && hit.expiresAtNanos() - nanoTime.getAsLong() > 0) return hit.prepared();
      entries.remove(key);
    }
    // Outside the lock: preparing takes seconds, and two identical misses at once merely both prepare.
    AnswerService.Prepared prepared = prepare.call();
    synchronized (entries) {
      entries.put(key, new Cached(prepared, nanoTime.getAsLong() + TTL.toNanos()));
    }
    return prepared;
  }

  int size() {
    synchronized (entries) {
      return entries.size();
    }
  }

  private static String key(UUID crateId, String actor, AnswerService.Request request) {
    var digest = new StringBuilder(request.question() == null ? "" : request.question());
    if (request.history() != null)
      for (var message : request.history())
        digest.append('\u0000').append(message.role()).append('\u0001').append(message.content());
    return crateId + "|" + actor + "|" + Hashing.sha256(digest.toString());
  }
}
