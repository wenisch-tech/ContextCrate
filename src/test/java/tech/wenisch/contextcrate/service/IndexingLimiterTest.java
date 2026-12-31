package tech.wenisch.contextcrate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.embedding.EmbeddingProvider;

class IndexingLimiterTest {
  private final UUID crate = UUID.randomUUID();

  @Test
  void neverRunsMoreRequestsOfACrateThanItsLimit() throws Exception {
    var limiter = new IndexingLimiter(id -> 3);
    var running = new AtomicInteger();
    var highest = new AtomicInteger();

    try (var executor = Executors.newFixedThreadPool(12)) {
      var futures = new ArrayList<Future<?>>();
      for (int i = 0; i < 36; i++)
        futures.add(executor.submit(() -> limiter.call(crate, () -> {
          highest.accumulateAndGet(running.incrementAndGet(), Math::max);
          Thread.sleep(10);
          running.decrementAndGet();
          return null;
        })));
      for (var future : futures) future.get(10, TimeUnit.SECONDS);
    }

    assertThat(highest).hasValue(3);
  }

  @Test
  void aCrateAtItsLimitDoesNotHoldBackAnotherCrate() throws Exception {
    var limiter = new IndexingLimiter(id -> 1);

    try (ExecutorService executor = Executors.newSingleThreadExecutor(); var permit = limiter.acquire(crate)) {
      var other = executor.submit(() -> limiter.call(UUID.randomUUID(), () -> "sent"));
      assertThat(other.get(5, TimeUnit.SECONDS)).isEqualTo("sent");
    }
  }

  @Test
  void allCratesOfOneUserShareTheLimitOfTheirRoleAndNoSlotIsLost() throws Exception {
    var user = UUID.randomUUID();
    var role = tech.wenisch.contextcrate.role.TestPermissions.role("Two", java.util.Set.of(),
        java.util.Map.of(tech.wenisch.contextcrate.role.Limit.PARALLEL_INDEXING, 2L));
    var permissions = tech.wenisch.contextcrate.role.TestPermissions.service(
        tech.wenisch.contextcrate.role.EffectivePermissions.merge(List.of(role)));
    org.mockito.Mockito.when(permissions.responsibleUser(org.mockito.ArgumentMatchers.any())).thenReturn(user);
    var limiter = new IndexingLimiter(id -> 3);
    limiter.setPermissions(permissions);
    var crates = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    var running = new AtomicInteger();
    var highest = new AtomicInteger();

    try (var executor = Executors.newFixedThreadPool(12)) {
      var futures = new ArrayList<Future<?>>();
      for (int i = 0; i < 36; i++) {
        var id = crates.get(i % 3);
        futures.add(executor.submit(() -> limiter.call(id, () -> {
          highest.accumulateAndGet(running.incrementAndGet(), Math::max);
          Thread.sleep(10);
          running.decrementAndGet();
          return null;
        })));
      }
      for (var future : futures) future.get(10, TimeUnit.SECONDS);
    }
    assertThat(highest).hasValue(2);

    // Every slot is free again: both can be taken at once.
    try (var one = limiter.acquire(crates.get(0)); var two = limiter.acquire(crates.get(1))) {
      assertThat(one).isNotNull();
    }
  }

  @Test
  void aRaisedLimitReleasesAWaitingRequest() throws Exception {
    var limit = new AtomicInteger(1);
    var limiter = new IndexingLimiter(id -> limit.get());
    var sent = new CountDownLatch(1);

    var executor = Executors.newSingleThreadExecutor();
    try (var permit = limiter.acquire(crate)) {
      executor.submit(() -> limiter.call(crate, () -> {
        sent.countDown();
        return null;
      }));
      assertThat(sent.await(200, TimeUnit.MILLISECONDS)).isFalse();

      limit.set(2);

      assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void aFailedRequestGivesItsPermitBack() {
    var limiter = new IndexingLimiter(id -> 1);

    assertThatThrownBy(() -> limiter.call(crate, () -> {
      throw new IllegalStateException("boom");
    })).hasMessage("boom");

    assertThat(limiter.<String, RuntimeException>call(crate, () -> "next")).isEqualTo("next");
  }

  @Test
  void embedsInBatchesAndKeepsTheOrderOfQuestionsAndPassages() throws Exception {
    var batches = new ArrayList<String>();
    EmbeddingProvider embeddings = new EmbeddingProvider() {
      @Override public ModelDescriptor descriptor() { return null; }
      @Override public boolean available() { return true; }
      @Override public List<float[]> embedDocuments(List<String> texts) { return vectors("passages", texts); }
      @Override public List<float[]> embedQueries(List<String> texts) { return vectors("questions", texts); }
      private List<float[]> vectors(String kind, List<String> texts) {
        batches.add(kind + ":" + texts.size());
        return texts.stream().map(text -> new float[] {Float.parseFloat(text)}).toList();
      }
    };
    // every third text is a generated question
    var texts = IntStream.range(0, 60).mapToObj(i -> new IndexingLimiter.Text(String.valueOf(i), i % 3 == 0)).toList();

    var vectors = IndexingLimiter.unlimited().embed(embeddings, crate, texts);

    assertThat(batches).containsExactly("passages:32", "passages:8", "questions:20");
    assertThat(vectors).extracting(vector -> (int) vector[0]).containsExactlyElementsOf(IntStream.range(0, 60).boxed().toList());
  }
}
