package tech.wenisch.contextcrate.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;
import java.util.function.ToIntFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.embedding.EmbeddingProvider;

/**
 * Caps how many model requests the indexing of one crate runs at the same time, across embeddings, image
 * descriptions and chat-model calls, per application instance. A second gate, always entered after the one of the crate,
 * caps the requests of all crates one user is responsible for. Answering and search queries do not go through here.
 *
 * <p>Wrap only the model request itself: a call that waits for a permit while it holds one can deadlock.
 */
@Component
public class IndexingLimiter {
  public static final int EMBED_BATCH = 32;

  /** A text to embed; a generated question is embedded like a user question, everything else like a passage. */
  public record Text(String text, boolean question) {}

  /** A model request. */
  public interface Request<T, E extends Exception> {
    T send() throws E;
  }

  /** A free slot of one crate; close it when the request is over. */
  public interface Permit extends AutoCloseable {
    @Override
    void close();
  }

  private static final class Gate {
    final ReentrantLock lock = new ReentrantLock();
    final Condition released = lock.newCondition();
    int running;
  }

  private final ToIntFunction<UUID> limit;
  private final ConcurrentHashMap<UUID, Gate> gates = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<UUID, Gate> userGates = new ConcurrentHashMap<>();

  private tech.wenisch.contextcrate.role.PermissionService permissions;

  @Autowired(required = false)
  void setPermissions(tech.wenisch.contextcrate.role.PermissionService permissions) { this.permissions = permissions; }

  @Autowired
  public IndexingLimiter(RagSettingsService settings) {
    this(crateId -> settings.current(crateId).getIndexingMaxParallelRequests());
  }

  IndexingLimiter(ToIntFunction<UUID> limit) {
    this.limit = limit;
  }

  /** For services that are constructed by hand, without crate settings. */
  public static IndexingLimiter unlimited() {
    return new IndexingLimiter(crateId -> Integer.MAX_VALUE);
  }

  /** Sends the request as soon as the crate has a free permit. */
  public <T, E extends Exception> T call(UUID crateId, Request<T, E> request) throws E {
    try (var permit = acquire(crateId)) {
      return request.send();
    }
  }

  /**
   * Waits until the crate has a free permit. Use this instead of {@link #call} where the request is timed, so that the
   * waiting is not counted as model latency.
   */
  public Permit acquire(UUID crateId) {
    if (crateId == null) return () -> {};
    Permit crate = enter(gates, crateId, () -> limit.applyAsInt(crateId));
    UUID user = permissions == null ? null : permissions.responsibleUser(crateId);
    if (user == null) return crate;
    try {
      Permit all = enter(userGates, user, () -> {
        long max = permissions.forUser(user).limit(tech.wenisch.contextcrate.role.Limit.PARALLEL_INDEXING);
        return max == 0 ? Integer.MAX_VALUE : (int) Math.min(max, Integer.MAX_VALUE);
      });
      return () -> {
        try { all.close(); } finally { crate.close(); }
      };
    } catch (RuntimeException | Error e) {
      crate.close();
      throw e;
    }
  }

  private static Permit enter(ConcurrentHashMap<UUID, Gate> gates, UUID key, IntSupplier limit) {
    Gate gate = gates.computeIfAbsent(key, ignored -> new Gate());
    await(limit, gate);
    return () -> {
      gate.lock.lock();
      try {
        gate.running--;
        gate.released.signal();
      } finally {
        gate.lock.unlock();
      }
    };
  }

  private static void await(IntSupplier limit, Gate gate) {
    try {
      while (true) {
        // Read outside the lock (it is a database query) and again after every wait, so that a change of the setting
        // reaches an ingestion that is already running.
        int max = Math.max(1, limit.getAsInt());
        gate.lock.lockInterruptibly();
        try {
          if (gate.running < max) {
            gate.running++;
            return;
          }
          gate.released.await(1, TimeUnit.SECONDS);
        } finally {
          gate.lock.unlock();
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("Interrupted while waiting to send a model request");
    }
  }

  /**
   * Embeds the texts of an indexing run in batches, each batch being one request under the crate's limit. The caller
   * must have the crate set in the {@code CrateContext}.
   *
   * @return one vector per text, in the order of the input
   */
  public List<float[]> embed(EmbeddingProvider embeddings, UUID crateId, List<Text> texts) throws Exception {
    float[][] out = new float[texts.size()][];
    for (boolean questions : new boolean[] {false, true}) {
      List<Integer> slots = new ArrayList<>();
      for (int i = 0; i < texts.size(); i++) if (texts.get(i).question() == questions) slots.add(i);
      for (int from = 0; from < slots.size(); from += EMBED_BATCH) {
        List<Integer> part = slots.subList(from, Math.min(slots.size(), from + EMBED_BATCH));
        List<String> batch = part.stream().map(i -> texts.get(i).text()).toList();
        List<float[]> vectors =
            call(crateId, () -> questions ? embeddings.embedQueries(batch) : embeddings.embedDocuments(batch));
        if (vectors.size() != batch.size()) throw new IllegalStateException("Embedding count mismatch");
        for (int i = 0; i < part.size(); i++) out[part.get(i)] = vectors.get(i);
      }
    }
    return Arrays.asList(out);
  }
}
