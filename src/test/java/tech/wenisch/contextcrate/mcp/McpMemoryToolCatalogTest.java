package tech.wenisch.contextcrate.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpMemoryToolCatalogTest {
  @Test
  void advertisesExactlyTheEightMemoryToolsWithObjectSchemas() {
    var tools = new McpMemoryToolCatalog().tools();

    assertThat(tools).extracting(tool -> tool.get("name"))
        .containsExactly("memory_store", "memory_recall", "memory_get", "memory_list", "memory_forget",
            "memory_resolve_entity", "memory_resolve_conflict", "memory_facts");
    for (var tool : tools) {
      var schema = (Map<?, ?>) tool.get("inputSchema");
      assertThat(schema.get("type")).isEqualTo("object");
      var properties = (Map<?, ?>) schema.get("properties");
      var required = (List<?>) schema.get("required");
      if (required != null) for (var name : required) assertThat(properties.containsKey(name)).isTrue();
    }
  }

  @Test
  void factsCanConnectAndBeFollowed() {
    var tools = new McpMemoryToolCatalog().tools();
    var store = (Map<?, ?>) ((Map<?, ?>) tools.getFirst().get("inputSchema")).get("properties");
    var fact = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) store.get("facts")).get("items")).get("properties");
    assertThat(fact.keySet().stream().map(String::valueOf)).contains("predicate", "object");
    var facts = (Map<?, ?>) ((Map<?, ?>) tools.getLast().get("inputSchema")).get("properties");
    assertThat(facts.containsKey("hops")).isTrue();
  }
}
