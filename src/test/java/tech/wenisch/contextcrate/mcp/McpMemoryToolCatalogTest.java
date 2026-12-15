package tech.wenisch.contextcrate.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpMemoryToolCatalogTest {
  @Test
  void advertisesExactlyTheFiveMemoryToolsWithObjectSchemas() {
    var tools = new McpMemoryToolCatalog().tools();

    assertThat(tools).extracting(tool -> tool.get("name"))
        .containsExactly("memory_store", "memory_recall", "memory_get", "memory_list", "memory_forget");
    for (var tool : tools) {
      var schema = (Map<?, ?>) tool.get("inputSchema");
      assertThat(schema.get("type")).isEqualTo("object");
      var properties = (Map<?, ?>) schema.get("properties");
      var required = (List<?>) schema.get("required");
      if (required != null) for (var name : required) assertThat(properties.containsKey(name)).isTrue();
    }
  }
}
