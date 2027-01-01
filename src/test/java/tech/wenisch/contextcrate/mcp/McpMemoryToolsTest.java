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

  private static MemoryService.Recalled recalled(String mode, List<MemoryService.Match> entries) {
    return new MemoryService.Recalled(mode, null, null, null, entries);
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
    verify(memory, never()).recallFor(any(), any(), anyInt(), any(), any());
  }

  @Test
  void aPendingNameAsksTheUserAndTheAnswerIsPassedOn() throws Exception {
    var candidate = new tech.wenisch.contextcrate.memory.EntityResolutionService.Candidate(UUID.randomUUID(),
        "Anna Müller", "PERSON", List.of("Anna Müller"), List.of());
    var mention = UUID.randomUUID();
    var pending = new tech.wenisch.contextcrate.memory.EntityResolutionService.Resolved(mention, UUID.randomUUID(),
        "Anna", "PERSON", "pending", null, null, List.of(candidate), "Anna called");
    when(memory.store(any(), any())).thenReturn(new MemoryService.StoreResult(UUID.randomUUID(), Instant.now(), true,
        null, false, List.of(pending)));

    var result = call("memory_store", "{\"content\":\"Anna called\",\"entities\":[{\"name\":\"Anna\"}]}");

    assertThat(text(result)).contains("Ask the user who \"Anna\" is").contains("Anna Müller").contains(mention.toString());

    when(memory.resolveEntity(crate.getId(), mention, candidate.id(), false)).thenReturn(
        new tech.wenisch.contextcrate.memory.EntityResolutionService.Resolved(mention, UUID.randomUUID(), "Anna",
            "PERSON", "linked", candidate.id(), "Anna Müller", List.of(), "Anna called"));
    var answered = call("memory_resolve_entity",
        "{\"mentionId\":\"" + mention + "\",\"entityId\":\"" + candidate.id() + "\"}");
    assertThat(text(answered)).contains("linked to Anna Müller");
  }

  @Test
  void connectionsArePassedInAndShown() throws Exception {
    var source = UUID.randomUUID();
    var line = new tech.wenisch.contextcrate.memory.MemoryFactService.Connection("Anna -employer-> Corvus", List.of(source));
    when(memory.store(any(), any())).thenReturn(new MemoryService.StoreResult(UUID.randomUUID(), Instant.now(), true));
    call("memory_store", "{\"content\":\"x\",\"facts\":[{\"subject\":\"Anna\",\"predicate\":\"works on\",\"object\":\"Falcon\"}]}");
    var request = org.mockito.ArgumentCaptor.forClass(MemoryService.StoreRequest.class);
    verify(memory).store(any(), request.capture());
    assertThat(request.getValue().facts().getFirst().predicate()).isEqualTo("works on");
    assertThat(request.getValue().facts().getFirst().object()).isEqualTo("Falcon");

    when(memory.factsAbout(crate.getId(), "Anna")).thenReturn(List.of());
    when(memory.connections(crate.getId(), "Anna", 3)).thenReturn(List.of(line));
    var facts = call("memory_facts", "{\"entity\":\"Anna\",\"hops\":3}");
    assertThat(text(facts)).contains("Connections:", "- Anna -employer-> Corvus");
    assertThat(String.valueOf(facts)).contains(source.toString());

    var match = match("Anna is at Corvus");
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("smart", List.of(match)));
    when(memory.factsFor(any(), any(), any())).thenReturn(new tech.wenisch.contextcrate.memory.MemoryFactService.Knowledge(
        "Known connections:\n- Anna -employer-> Corvus\n", Map.of(), List.of(), 10, true, List.of(line)));
    var recall = call("memory_recall", "{\"query\":\"Anna\"}");
    assertThat(text(recall)).contains("Known connections:");
    assertThat(String.valueOf(recall)).contains("connections", source.toString());
  }

  @Test
  void recallShowsKnownFactsAndNotesOutdatedEntries() throws Exception {
    var match = match("I work at Acme");
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("smart", List.of(match)));
    when(memory.factsFor(any(), any(), any())).thenReturn(new tech.wenisch.contextcrate.memory.MemoryFactService.Knowledge(
        "- user: employer Corvus\n", Map.of(match.entry().id(), "outdated: employer is now Corvus"), List.of(), 10, false, List.of()));

    var result = call("memory_recall", "{\"query\":\"work\"}");

    assertThat(text(result)).startsWith("Known facts").contains("employer Corvus")
        .contains("(outdated: employer is now Corvus)").contains("I work at Acme");
  }

  @Test
  void recordsAnswerWhenNoEntryMatches() throws Exception {
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("smart", List.of()));
    when(memory.factsFor(any(), any(), any())).thenReturn(new tech.wenisch.contextcrate.memory.MemoryFactService.Knowledge(
        "- Rex: status healthy\n", Map.of(), List.of(), 5, true, List.of()));

    var result = call("memory_recall", "{\"query\":\"How is Rex?\"}");

    assertThat(text(result)).contains("Rex: status healthy").contains("No memory entry matched");
  }

  @Test
  void lastKRecallNeedsNoQueryAndShowsOldestFirst() throws Exception {
    when(memory.recallMode(crate.getId())).thenReturn("last-k");
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("last-k", List.of(match("newer"), match("older"))));

    String rendered = text(call("memory_recall", "{}"));

    assertThat(rendered).startsWith("The last 2 entries, oldest first.");
    assertThat(rendered.indexOf("older")).isLessThan(rendered.indexOf("newer"));
  }

  @Test
  void fullRecallDropsTheOldestEntriesWhenOverBudget() throws Exception {
    when(memory.recallMode(crate.getId())).thenReturn("full");
    String big = "b".repeat(15_000);
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("full", List.of(match("c" + big), match("b" + big), match("a" + big))));

    String rendered = text(call("memory_recall", "{}"));

    assertThat(rendered).contains("1 oldest entries were omitted").contains("[1]").contains("[2]").doesNotContain("[3]");
    assertThat(rendered.indexOf("b" + "b".repeat(10))).isLessThan(rendered.indexOf("c" + "b".repeat(10)));
  }

  @Test
  void aSummaryComesBeforeTheEntriesSinceIt() throws Exception {
    when(memory.recallMode(crate.getId())).thenReturn("full");
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(new MemoryService.Recalled("full", "s1",
        "## Facts\n- a\n## Decisions\n- none\n## Open questions\n- none", Instant.now(), List.of(match("latest"))));

    String rendered = text(call("memory_recall", "{\"sessionId\":\"s1\"}"));

    assertThat(rendered).contains("Summary of the earlier conversation").contains("## Facts").contains("Entries since the summary, 1");
    assertThat(rendered.indexOf("## Facts")).isLessThan(rendered.indexOf("latest"));
  }

  @Test
  void aNewSessionIsReturnedWithTheInstructionToReuseIt() throws Exception {
    when(memory.store(any(), any())).thenReturn(new MemoryService.StoreResult(UUID.randomUUID(), Instant.now(), true, "sess-abc", true));

    var result = call("memory_store", "{\"content\":\"x\"}");

    assertThat(text(result)).contains("sess-abc").contains("every further memory call");
    assertThat(((Map<?, ?>) result.get(McpProtocol.STRUCTURED_CONTENT)).get("sessionId")).isEqualTo("sess-abc");
  }

  @Test
  void boundsTheLimit() throws Exception {
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("smart", List.of()));

    call("memory_recall", "{\"query\":\"q\",\"limit\":1000}");

    verify(memory).recallFor(crate.getId(), "q", McpTools.SEARCH_MAX_LIMIT, null, null);
  }

  @Test
  void staysWithinTheOutputBudgetAndSaysSo() throws Exception {
    String passage = "a".repeat(30_000);
    when(memory.recallFor(any(), any(), anyInt(), any(), any())).thenReturn(recalled("smart", List.of(match(passage), match(passage), match(passage))));

    String rendered = text(call("memory_recall", "{\"query\":\"q\"}"));

    assertThat(rendered.length()).isLessThan(McpTools.SEARCH_CHARACTER_BUDGET + 1_000);
    assertThat(rendered).contains("[2]").doesNotContain("[3]").contains("1 further entries were omitted");
  }

  @Test
  void says_whenAStoredEntryIsStillIndexing() throws Exception {
    when(memory.store(any(), any())).thenReturn(new MemoryService.StoreResult(UUID.randomUUID(), Instant.now(), false));

    assertThat(text(call("memory_store", "{\"content\":\"x\"}"))).contains("processed in the background");
  }
}
