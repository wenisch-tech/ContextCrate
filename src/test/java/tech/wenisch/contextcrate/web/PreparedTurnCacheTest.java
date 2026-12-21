package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.answer.AnswerService;

class PreparedTurnCacheTest {
  private final AtomicLong clock = new AtomicLong(1_000);
  private final PreparedTurnCache cache = new PreparedTurnCache(clock::get);
  private final AtomicInteger prepared = new AtomicInteger();
  private final UUID crate = UUID.randomUUID();

  private AnswerService.Request request(String question) {
    return new AnswerService.Request(crate, question, null, null, null, null, List.of());
  }

  private AnswerService.Prepared prepare(AnswerService.Request request) {
    prepared.incrementAndGet();
    return new AnswerService.Prepared(request.crateId(), request.question(), List.of(), "lexical", List.of(), "actor",
        false, true, true, false, "revise-once");
  }

  private AnswerService.Prepared lookup(String actor, String question) throws Exception {
    var request = request(question);
    return cache.getOrPrepare(crate, actor, request, () -> prepare(request));
  }

  @Test
  void theSameQuestionIsRetrievedOnce() throws Exception {
    var first = lookup("alice", "q");
    var second = lookup("alice", "q");

    assertThat(second).isSameAs(first);
    assertThat(prepared).hasValue(1);
  }

  @Test
  void anotherCallerNeverReceivesAnEntryPreparedForSomeoneElse() throws Exception {
    lookup("alice", "q");
    lookup("bob", "q");

    assertThat(prepared).hasValue(2);
  }

  @Test
  void theHistoryIsPartOfTheKey() throws Exception {
    var withHistory = new AnswerService.Request(crate, "q", null, null, null, null,
        List.of(new AnswerService.HistoryMessage("user", "earlier")));
    cache.getOrPrepare(crate, "alice", request("q"), () -> prepare(request("q")));
    cache.getOrPrepare(crate, "alice", withHistory, () -> prepare(withHistory));

    assertThat(prepared).hasValue(2);
  }

  @Test
  void anEntryExpiresSoAChangedIndexShowsUp() throws Exception {
    lookup("alice", "q");
    clock.addAndGet(PreparedTurnCache.TTL.toNanos() + 1);
    lookup("alice", "q");

    assertThat(prepared).hasValue(2);
  }

  @Test
  void anEntryIsStillServedJustBeforeItExpires() throws Exception {
    lookup("alice", "q");
    clock.addAndGet(PreparedTurnCache.TTL.toNanos() - 1);
    lookup("alice", "q");

    assertThat(prepared).hasValue(1);
  }

  @Test
  void theCacheIsBounded() throws Exception {
    for (int i = 0; i < PreparedTurnCache.MAX_ENTRIES + 50; i++) lookup("alice", "question " + i);

    assertThat(cache.size()).isEqualTo(PreparedTurnCache.MAX_ENTRIES);
  }

  @Test
  void aFailedPreparationIsNotCached() throws Exception {
    var request = request("q");
    try {
      cache.getOrPrepare(crate, "alice", request, () -> {
        throw new IllegalStateException("search is down");
      });
    } catch (IllegalStateException expected) {
      // The caller sees the failure; the next request must try again.
    }
    lookup("alice", "q");

    assertThat(prepared).hasValue(1);
    assertThat(cache.size()).isEqualTo(1);
  }
}
