package tech.wenisch.contextcrate.mcp;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** The tools of one MCP server: what it advertises and what a call does. */
interface McpToolSet {
  /** Tool definitions as plain maps; {@link McpToolAdapter} turns them into protocol objects. */
  List<Map<String, Object>> definitions();

  /** One-paragraph orientation returned from {@code initialize}. */
  String instructions();

  /**
   * @param pathCrateId crate from the request path, or null on the global endpoint
   * @param crateSeen receives the crate the call resolved to, for metrics
   */
  Map<String, Object> call(String name, UUID pathCrateId, JsonNode arguments, UUID[] crateSeen) throws Exception;
}
