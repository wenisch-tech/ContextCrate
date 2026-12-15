package tech.wenisch.contextcrate.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/**
 * An administrator-managed model endpoint that crate owners can select by name. The endpoint URL
 * and API key never leave the server: only {@link #getId()}, {@link #getName()} and
 * {@link #getKind()} are ever shown to non-administrators.
 */
@Entity
@Table(name = "shared_model")
public class SharedModel {
  /** JUDGE is an OpenAI-compatible chat model used only by RAG evaluation; it is selected by administrators. */
  public enum Kind { EMBEDDING, RERANKING, ANSWER, JUDGE }

  @Id private UUID id;
  @Column(nullable = false, length = 120) private String name;
  @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private Kind kind;
  @Column(name = "base_url", nullable = false, length = 2000) private String baseUrl;
  @Column(nullable = false, length = 500) private String model;
  @Column(name = "api_key", length = 2000) private String apiKey;
  private Integer dimensions;
  @Column(name = "max_input_characters") private Integer maxInputCharacters;
  @Column(name = "timeout_seconds") private Integer timeoutSeconds;
  @Column(name = "max_output_tokens") private Integer maxOutputTokens;
  @Column(name = "available_to_users", nullable = false) private boolean availableToUsers;
  @Column(name = "default_for_new_crates", nullable = false) private boolean defaultForNewCrates;
  @Column(name = "created_at", nullable = false) private Instant createdAt;
  @Column(name = "updated_at", nullable = false) private Instant updatedAt;

  protected SharedModel() {}

  public SharedModel(Kind kind) {
    this.id = UUID.randomUUID(); this.kind = kind; this.createdAt = Instant.now(); this.updatedAt = createdAt;
  }

  /** A blank {@code apiKey} keeps the stored key, matching the per-crate provider forms. */
  public void update(String name, String baseUrl, String model, String apiKey, Integer dimensions,
      Integer maxInputCharacters, Integer timeoutSeconds, boolean availableToUsers, boolean defaultForNewCrates) {
    this.name = name; this.baseUrl = baseUrl; this.model = model;
    if (apiKey != null && !apiKey.isBlank()) this.apiKey = apiKey;
    this.dimensions = dimensions; this.maxInputCharacters = maxInputCharacters;
    this.timeoutSeconds = timeoutSeconds; this.availableToUsers = availableToUsers;
    this.defaultForNewCrates = availableToUsers && defaultForNewCrates;
    this.updatedAt = Instant.now();
  }

  public UUID getId() { return id; }
  public String getName() { return name; }
  public Kind getKind() { return kind; }
  public String getBaseUrl() { return baseUrl; }
  public String getModel() { return model; }
  public String getApiKey() { return apiKey; }
  public boolean hasApiKey() { return apiKey != null && !apiKey.isBlank(); }
  public Integer getDimensions() { return dimensions; }
  public Integer getMaxInputCharacters() { return maxInputCharacters; }
  public Integer getTimeoutSeconds() { return timeoutSeconds; }
  /** Output-token limit for this model; {@code null} uses the application default. */
  public Integer getMaxOutputTokens() { return maxOutputTokens; }
  public void setMaxOutputTokens(Integer maxOutputTokens) { this.maxOutputTokens = maxOutputTokens; this.updatedAt = Instant.now(); }
  public boolean isAvailableToUsers() { return availableToUsers; }
  public boolean isDefaultForNewCrates() { return defaultForNewCrates; }
  public void clearDefault() { this.defaultForNewCrates = false; }
}
