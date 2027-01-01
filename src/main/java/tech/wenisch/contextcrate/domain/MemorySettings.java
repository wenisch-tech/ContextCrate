package tech.wenisch.contextcrate.domain;

import jakarta.persistence.*;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Per-crate settings of an agent memory: what recall returns, how names and facts are read, and how far connections are
 * followed. They are independent of {@link RagSettings}; only the retrieval settings that the indexer and the search
 * read for both kinds of crate stay there.
 */
@Entity
@Table(name = "crate_memory_settings")
public class MemorySettings {
  public static final Set<String> MODES = Set.of("full", "last-k", "smart", "token-budget");
  public static final Set<String> ENTITY_SOURCES = Set.of("both", "agent", "server", "off");
  public static final List<String> TOKENIZERS = List.of("o200k_base", "cl100k_base");
  public static final int DEFAULT_HOP_DEPTH = 2, MAX_HOP_DEPTH = 5, DEFAULT_PATHS = 20, MAX_PATHS = 100;

  @Id @Column(name = "crate_id") private UUID crateId;
  /** How an entry is turned into the records to save. */
  @Column(nullable = false, length = 32) private String strategy = "raw";
  /** What memory_recall returns: all entries (full), the newest K (last-k), a token window or the best matches (smart). */
  @Column(name = "recall_mode", nullable = false, length = 16) private String mode = "smart";
  @Column(name = "last_k", nullable = false) private int lastK = 6;
  @Column(name = "token_budget", nullable = false) private int tokenBudget = 4000;
  @Column(nullable = false, length = 32) private String tokenizer = "o200k_base";
  /** The agent is asked to pass a session id; the server creates one when it is missing. */
  @Column(name = "sessions_enabled", nullable = false) private boolean sessionsEnabled;
  /** Where the names to resolve come from: the agent, the server's answer model, both, or nowhere. */
  @Column(name = "entity_source", nullable = false, length = 16) private String entitySource = "both";
  @Column(name = "facts_enabled", nullable = false) private boolean factsEnabled;
  /** Facts can link two records, and recall follows these connections. */
  @Column(name = "relations_enabled", nullable = false) private boolean relationsEnabled;
  @Column(name = "hop_depth", nullable = false) private int hopDepth = DEFAULT_HOP_DEPTH;
  /** The most connection lines one recall adds. */
  @Column(name = "max_paths", nullable = false) private int maxPaths = DEFAULT_PATHS;

  /** memory_store answers once the entry is indexed and its names and facts are read, not as soon as it is saved. */
  @Column(name = "wait_for_store", nullable = false) private boolean waitForStore;

  protected MemorySettings() {}
  public MemorySettings(UUID crateId) { this.crateId = crateId; }

  public UUID getCrateId() { return crateId; }
  public String getStrategy() { return strategy; }
  public String getMode() { return mode; }
  public int getLastK() { return lastK; }
  public int getTokenBudget() { return tokenBudget; }
  public String getTokenizer() { return tokenizer; }
  public boolean isSessionsEnabled() { return sessionsEnabled; }
  public String getEntitySource() { return entitySource; }
  public boolean isFactsEnabled() { return factsEnabled; }
  public boolean isRelationsEnabled() { return relationsEnabled; }
  public int getHopDepth() { return hopDepth; }
  public int getMaxPaths() { return maxPaths; }

  public void updateMode(String mode, int lastK) {
    if (mode == null || !MODES.contains(mode))
      throw new IllegalArgumentException("memory mode must be one of full, last-k, smart, token-budget");
    this.mode = mode;
    this.lastK = Math.max(1, Math.min(lastK, 100));
  }

  public void updateTokens(int budget, String tokenizer) {
    if (tokenizer == null || !TOKENIZERS.contains(tokenizer))
      throw new IllegalArgumentException("tokenizer must be one of " + String.join(", ", TOKENIZERS));
    this.tokenBudget = Math.max(100, Math.min(budget, 1_000_000));
    this.tokenizer = tokenizer;
  }

  public void updateSessions(boolean enabled) { this.sessionsEnabled = enabled; }

  public boolean isWaitForStore() { return waitForStore; }

  public void updateWaitForStore(boolean wait) { this.waitForStore = wait; }

  public void updateEntitySource(String source) {
    if (source == null || !ENTITY_SOURCES.contains(source))
      throw new IllegalArgumentException("memory entity source must be one of both, agent, server, off");
    this.entitySource = source;
  }

  public void updateFacts(boolean enabled) { this.factsEnabled = enabled; }

  public void updateConnections(boolean relations, int hopDepth, int maxPaths) {
    if (hopDepth < 1 || hopDepth > MAX_HOP_DEPTH)
      throw new IllegalArgumentException("hop depth must be between 1 and " + MAX_HOP_DEPTH);
    if (maxPaths < 1 || maxPaths > MAX_PATHS)
      throw new IllegalArgumentException("connection lines must be between 1 and " + MAX_PATHS);
    this.relationsEnabled = relations;
    this.hopDepth = hopDepth;
    this.maxPaths = maxPaths;
  }
}
