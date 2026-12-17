package tech.wenisch.contextcrate.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.memory.MemoryService;
import tools.jackson.databind.json.JsonMapper;

class McpMemoryToolsTest {
  private final MemoryService memory = mock(MemoryService.class);
  private final McpCrateResolver resolver = mock(McpCrateResolver.class);
  private final McpMemoryTools tools = new McpMemoryTools(memory, resolver, new McpMemoryToolCatalog());
  private final Crate crate = new Crate(UUID.randomUUID(), "Memory", null, null, Crate.Kind.MEMORY);
  private final JsonMapper mapper = JsonMapper.builder().build();

  @BeforeEach
  void setUp() {
    when(resolver.resolveMemory(crate.getId())).thenReturn(crate);
    when(memory.recallMode(crate.getId())).thenReturn("smart");
  }

  private Map<String, Object> call(String name, String arguments) throws Exception {
    return tools.call(name, crate.getId(), mapper.readTree(arguments), new UUID[1]);
  }

  private static String text(Map<String, Object> result) {
    return String.valueOf(((Map<?, ?>) ((List<?>) result.get(McpProtocol.CONTENT)).getFirst()).get(McpProtocol.TEXT));
  }

  private static MemoryService.Match match(String passage) {
    return new MemoryService.Match(new MemoryService.Entry(UUID.randomUUID(), Instant.now(), passage, "s1", "user",
        List.of("ops"), null, "api-key:agent"), passage, 1f);
  }

  @Test
  void rejectsBadArgumentsBeforeTouchingMemory() throws Exception {
    assertThat(call("memory_recall", "{}").get(McpProtocol.IS_ERROR)).isEqualTo(true);
    assertThat(call("memory_store", "{\"content\":\"x\",\"tags\":\"ops\"}").get(McpProtocol.IS_ERROR)).isEqualTo(true);
    assertThat(call("memory_list", "{\"order\":\"random\"}").get(McpProtocol.IS_ERROR)).isEqualTo(true);
    verify(memory, never()).recall(any(), any(), anyInt(), any());
  }

  @Test
  void lastKRecallNeedsNoQueryAndShowsOldestFirst() throws Exception {
    when(memory.recallMode(crate.getId())).thenReturn("last-k");
    when(memory.recall(any(), any(), anyInt(), any())).thenReturn(List.of(match("newer"), match("older")));

    String rendered = text(call("memory_recall", "{}"));

    assertThat(rendered).startsWith("The last 2 entries, oldest first.");
    assertThat(rendered.indexOf("older")).isLessThan(rendered.indexOf("newer"));
  }

  @Test
  void fullRecallDropsTheOldestEntriesWhenOverBudget() throws Exception {
    when(memory.recallMode(crate.getId())).thenReturn("full");
    String big = "b".repeat(15_000);
    when(memory.recall(any(), any(), anyInt(), any())).thenReturn(List.of(match("c" + big), match("b" + big), match("a" + big)));

    String rendered = text(call("memory_recall", "{}"));

    assertThat(rendered).contains("1 oldest entries were omitted").contains("[1]").contains("[2]").doesNotContain("[3]");
    assertThat(rendered.indexOf("b" + "b".repeat(10))).isLessThan(rendered.indexOf("c" + "b".repeat(10)));
  }

  @Test
  void boundsTheLimit() throws Exception {
    when(memory.recall(any(), any(), anyInt(), any())).thenReturn(List.of());

    call("memory_recall", "{\"query\":\"q\",\"limit\":1000}");

    verify(memory).recall(crate.getId(), "q", McpTools.SEARCH_MAX_LIMIT, null);
  }

  @Test
  void staysWithinTheOutputBudgetAndSaysSo() throws Exception {
    String passage = "a".repeat(30_000);
    when(memory.recall(any(), any(), anyInt(), any())).thenReturn(List.of(match(passage), match(passage), match(passage)));

    String rendered = text(call("memory_recall", "{\"query\":\"q\"}"));

    assertThat(rendered.length()).isLessThan(McpTools.SEARCH_CHARACTER_BUDGET + 1_000);
    assertThat(rendered).contains("[2]").doesNotContain("[3]").contains("1 further entries were omitted");
  }

  @Test
  void says_whenAStoredEntryIsStillIndexing() throws Exception {
    when(memory.store(any(), any())).thenReturn(new MemoryService.StoreResult(UUID.randomUUID(), Instant.now(), false));

    assertThat(text(call("memory_store", "{\"content\":\"x\"}"))).contains("still being indexed");
  }
}
