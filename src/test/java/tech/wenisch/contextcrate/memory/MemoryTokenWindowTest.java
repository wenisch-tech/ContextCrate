package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.service.CrateService;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:memory-token-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/it-data-memory-token/artifacts",
      "contextcrate.index.path=target/it-data-memory-token/index",
      "contextcrate.embeddings.enabled=false"
    })
@ActiveProfiles("test")
class MemoryTokenWindowTest {
  @Autowired MemoryService memory;
  @Autowired CrateService crates;
  @Autowired JdbcTemplate jdbc;
  @Autowired RagSettingsService rag;
  @Autowired TokenCounter counter;
  UUID crateId;

  @BeforeEach
  void setUp() {
    String email = jdbc.queryForObject("select email from app_user where role = 'ADMIN' fetch first 1 rows only", String.class);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(email, null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
    crateId = crates.create("Tokens", null, null, Crate.Kind.MEMORY).getId();
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private int cost(String text) {
    return counter.cost("o200k_base", text);
  }

  @Test
  void theOldestEntriesDropOutWhenTheBudgetIsFull() throws Exception {
    for (int i = 1; i <= 5; i++) memory.store(crateId, new MemoryService.StoreRequest("message number " + i));
    int each = cost("message number 1");
    rag.updateMemory(crateId, "token-budget", 6);

    rag.updateMemoryTokens(crateId, 100 * 100, "o200k_base");
    var all = memory.recallFor(crateId, null, 8, null, null);
    assertThat(all.entries()).hasSize(5);
    assertThat(all.window().hidden()).isZero();

    // Budget settings are clamped to at least 100 tokens, so use longer messages to fill it.
    String filler = "alpha beta gamma delta ".repeat(10);
    for (int i = 1; i <= 4; i++) memory.store(crateId, new MemoryService.StoreRequest("m" + i + " " + filler));
    int big = cost("m1 " + filler);
    rag.updateMemoryTokens(crateId, Math.max(100, 2 * big + 1), "o200k_base");
    var window = memory.recallFor(crateId, null, 8, null, null);
    int fit = (Math.max(100, 2 * big + 1)) / big;
    assertThat(window.entries()).hasSize(fit);
    assertThat(window.entries().get(0).entry().content()).startsWith("m4");
    assertThat(window.entries().get(fit - 1).entry().content()).startsWith("m" + (5 - fit));
    assertThat(window.window().used()).isLessThanOrEqualTo(window.window().budget());
    assertThat(window.window().hidden()).isEqualTo(9 - fit);
    // dropped from the recall only, the log is intact
    assertThat(memory.list(crateId, 50, 0, true).total()).isEqualTo(9);
    assertThat(each).isPositive();
  }

  @Test
  void aTokenizerChangeRecountsLazily() throws Exception {
    memory.store(crateId, new MemoryService.StoreRequest("hello world"));
    rag.updateMemory(crateId, "token-budget", 6);
    rag.updateMemoryTokens(crateId, 1000, "cl100k_base");
    memory.recallFor(crateId, null, 8, null, null);
    assertThat(jdbc.queryForObject("select memory_tokenizer from normalized_document where crate_id = ? and identity_uri like 'memory://%'",
        String.class, crateId)).isEqualTo("cl100k_base");
  }

  @Test
  void theNewestEntryIsReturnedEvenWhenItAloneIsOverTheBudget() throws Exception {
    memory.store(crateId, new MemoryService.StoreRequest("small"));
    memory.store(crateId, new MemoryService.StoreRequest("word ".repeat(500)));
    rag.updateMemory(crateId, "token-budget", 6);
    rag.updateMemoryTokens(crateId, 100, "o200k_base");
    var recalled = memory.recallFor(crateId, null, 8, null, null);
    assertThat(recalled.entries()).hasSize(1);
    assertThat(recalled.window().exceeds()).isTrue();
    assertThat(recalled.window().hidden()).isEqualTo(1);
  }
}
