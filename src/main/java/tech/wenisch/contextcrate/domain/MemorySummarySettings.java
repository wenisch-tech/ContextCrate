package tech.wenisch.contextcrate.domain;

import jakarta.persistence.*;
import java.util.UUID;

/**
 * Per-crate settings of the summary memory: whether it is on, after how many buffered messages the summary is
 * updated, and which model writes it. Without a model of its own the crate's answer model is used.
 */
@Entity
@Table(name = "crate_memory_summary_settings")
public class MemorySummarySettings {
  public static final int DEFAULT_TRIGGER = 10, MIN_TRIGGER = 2, MAX_TRIGGER = 200;

  @Id @Column(name = "crate_id") private UUID crateId;
  private boolean enabled;
  @Column(name = "trigger_messages", nullable = false) private int triggerMessages = DEFAULT_TRIGGER;
  @Column(name = "shared_model_id") private UUID sharedModelId;
  @Column(name = "base_url", length = 2000) private String baseUrl;
  @Column(length = 500) private String model;
  @Column(name = "api_key", length = 2000) private String apiKey;
  @Column(name = "timeout_seconds", nullable = false) private int timeoutSeconds = 120;

  protected MemorySummarySettings() {}
  public MemorySummarySettings(UUID crateId) { this.crateId = crateId; }

  public UUID getCrateId() { return crateId; }
  public boolean isEnabled() { return enabled; }
  public int getTriggerMessages() { return triggerMessages; }
  public UUID getSharedModelId() { return sharedModelId; }
  public String getBaseUrl() { return baseUrl; }
  public String getModel() { return model; }
  /** Never exposed through the API or the UI. */
  public String getApiKey() { return apiKey; }
  public int getTimeoutSeconds() { return timeoutSeconds; }
  public boolean hasApiKey() { return apiKey != null && !apiKey.isBlank(); }

  public void update(boolean enabled, int triggerMessages) {
    this.enabled = enabled;
    this.triggerMessages = triggerMessages;
  }

  /** A blank API key keeps the stored key. A shared model replaces the own endpoint. */
  public void updateModel(UUID sharedModelId, String baseUrl, String model, String apiKey, int timeoutSeconds) {
    this.sharedModelId = sharedModelId;
    this.baseUrl = sharedModelId == null ? baseUrl : null;
    this.model = sharedModelId == null ? model : null;
    if (sharedModelId != null) this.apiKey = null;
    else if (apiKey != null && !apiKey.isBlank()) this.apiKey = apiKey;
    this.timeoutSeconds = timeoutSeconds;
  }
}
