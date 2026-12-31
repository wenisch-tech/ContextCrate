package tech.wenisch.contextcrate.memory;

import java.net.URI;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.MemorySummarySettings;
import tech.wenisch.contextcrate.domain.SharedModel;
import tech.wenisch.contextcrate.repository.MemorySummarySettingsRepository;
import tech.wenisch.contextcrate.repository.SharedModelRepository;

/** Settings of the summary memory and the endpoint of the model that writes the summary. */
@Service
public class MemorySummarySettingsService {
  /** @param apiKey may be null */
  public record ModelConfig(String baseUrl, String model, String apiKey, int timeoutSeconds) {}

  /** What the UI and API show; the API key itself is never part of it. */
  public record View(boolean enabled, int triggerMessages, UUID sharedModelId, String sharedModelName, String baseUrl,
      String model, boolean hasApiKey, int timeoutSeconds, boolean ownModel) {}

  private final MemorySummarySettingsRepository settings;
  private final SharedModelRepository sharedModels;
  private RuntimeProviderSettings policy;

  public MemorySummarySettingsService(MemorySummarySettingsRepository settings, SharedModelRepository sharedModels) {
    this.settings = settings;
    this.sharedModels = sharedModels;
  }

  /** Gives access to the administrator's model policy ("custom endpoints" switch). */
  @Autowired(required = false)
  public void setPolicy(RuntimeProviderSettings policy) {
    this.policy = policy;
  }

  /** The stored settings or the defaults (off); the defaults are not stored until saved. */
  @Transactional(readOnly = true)
  public MemorySummarySettings current(UUID crateId) {
    return settings.findById(crateId).orElseGet(() -> new MemorySummarySettings(crateId));
  }

  @Transactional(readOnly = true)
  public View view(UUID crateId) {
    var value = current(crateId);
    String sharedName = value.getSharedModelId() == null ? null
        : sharedModels.findById(value.getSharedModelId()).map(SharedModel::getName).orElse(null);
    return new View(value.isEnabled(), value.getTriggerMessages(), value.getSharedModelId(), sharedName, value.getBaseUrl(),
        value.getModel(), value.hasApiKey(), value.getTimeoutSeconds(), model(crateId) != null);
  }

  @Transactional
  public MemorySummarySettings update(UUID crateId, boolean enabled, int triggerMessages) {
    if (triggerMessages < MemorySummarySettings.MIN_TRIGGER || triggerMessages > MemorySummarySettings.MAX_TRIGGER)
      throw new IllegalArgumentException("The summary trigger must be between " + MemorySummarySettings.MIN_TRIGGER
          + " and " + MemorySummarySettings.MAX_TRIGGER + " messages");
    var value = current(crateId);
    value.update(enabled, triggerMessages);
    return settings.save(value);
  }

  /** A shared model (kind ANSWER) or an own endpoint; with neither, the crate's answer model is used. */
  @Transactional
  public MemorySummarySettings updateModel(UUID crateId, UUID sharedModelId, String baseUrl, String model, String apiKey,
      int timeoutSeconds) {
    if (timeoutSeconds < 5 || timeoutSeconds > 600)
      throw new IllegalArgumentException("The summary model timeout must be between 5 and 600 seconds");
    if (sharedModelId != null) {
      var shared = sharedModels.findById(sharedModelId).orElseThrow(() -> new IllegalArgumentException("unknown model"));
      if (shared.getKind() != SharedModel.Kind.ANSWER) throw new IllegalArgumentException("selected model is not an answer model");
    } else if (baseUrl != null && !baseUrl.isBlank()) {
      try {
        URI uri = URI.create(baseUrl.trim());
        if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())))
          throw new IllegalArgumentException();
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("The summary model endpoint must be an http(s) URL");
      }
      if (model == null || model.isBlank()) throw new IllegalArgumentException("The summary model identifier is required");
    }
    var value = current(crateId);
    if (sharedModelId != null && policy != null)
      policy.requireSelectable(crateId, SharedModel.Kind.ANSWER, sharedModelId, value.getSharedModelId());
    if (sharedModelId == null && policy != null && !policy.allowCustomEndpoints(crateId)
        && (blank(baseUrl) != null || blank(model) != null || (apiKey != null && !apiKey.isBlank()))) {
      boolean unchanged = java.util.Objects.equals(blank(baseUrl), value.getBaseUrl())
          && java.util.Objects.equals(blank(model), value.getModel()) && (apiKey == null || apiKey.isBlank());
      if (!unchanged)
        throw new IllegalArgumentException("Custom endpoints are disabled by the administrator; choose a shared model instead");
    }
    value.updateModel(sharedModelId, blank(baseUrl), blank(model), apiKey, timeoutSeconds);
    return settings.save(value);
  }

  /** The endpoint of the summary model, or null when the crate has none of its own (the answer model is used then). */
  @Transactional(readOnly = true)
  public ModelConfig model(UUID crateId) {
    var value = settings.findById(crateId).orElse(null);
    if (value == null) return null;
    if (value.getSharedModelId() != null) {
      return sharedModels.findById(value.getSharedModelId()).filter(m -> m.getKind() == SharedModel.Kind.ANSWER)
          .map(m -> new ModelConfig(m.getBaseUrl(), m.getModel(), m.getApiKey(),
              m.getTimeoutSeconds() == null ? value.getTimeoutSeconds() : m.getTimeoutSeconds()))
          .orElse(null);
    }
    if (blank(value.getBaseUrl()) == null || blank(value.getModel()) == null) return null;
    return new ModelConfig(value.getBaseUrl(), value.getModel(), value.getApiKey(), value.getTimeoutSeconds());
  }

  private static String blank(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
}
