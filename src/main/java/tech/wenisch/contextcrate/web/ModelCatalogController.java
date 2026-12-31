package tech.wenisch.contextcrate.web;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.evaluation.EvaluationSettingsService;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.ModelCatalogService;
import tech.wenisch.contextcrate.service.ModelCatalogService.Protocol;
import tech.wenisch.contextcrate.service.SharedModelService;
import tech.wenisch.contextcrate.service.UserAdministrationService;

/**
 * Model suggestions for the configuration forms. Stored API keys never reach the browser, so a form
 * sends an empty key; the stored one is then used, but only for the URL it was stored with.
 */
@Controller
public class ModelCatalogController {
  private final ModelCatalogService catalog;
  private final CrateAccessService access;
  private final RuntimeProviderSettings providers;
  private final EvaluationSettingsService evaluation;
  private final SharedModelService sharedModels;
  private final UserAdministrationService administration;
  private final ContextCrateProperties properties;

  public ModelCatalogController(ModelCatalogService catalog, CrateAccessService access, RuntimeProviderSettings providers,
      EvaluationSettingsService evaluation, SharedModelService sharedModels, UserAdministrationService administration,
      ContextCrateProperties properties) {
    this.catalog = catalog; this.access = access; this.providers = providers; this.evaluation = evaluation;
    this.sharedModels = sharedModels; this.administration = administration; this.properties = properties;
  }

  /** An endpoint as it is stored, with the key that belongs to it. */
  private record Stored(String url, String key) {}

  @PostMapping("/crates/{crateId}/settings/providers/models")
  @ResponseBody
  ResponseEntity<Map<String, Object>> provider(@PathVariable UUID crateId, @RequestParam String target,
      @RequestParam(defaultValue = "") String baseUrl, @RequestParam(defaultValue = "") String apiKey) {
    requireCustomEndpoints(crateId);
    var own = providers.current(crateId);
    return switch (target) {
      case "embedding" -> {
        var fallback = properties.embeddings().openaiCompatible();
        yield answer(Protocol.OPENAI, baseUrl, apiKey, stored(own.getEmbeddingOpenaiBaseUrl(), own.getEmbeddingOpenaiApiKey(),
            fallback.baseUrl(), fallback.apiKey()));
      }
      case "reranking" -> {
        var fallback = properties.reranking().cohereCompatible();
        yield answer(Protocol.COHERE, baseUrl, apiKey, stored(own.getRerankingCohereBaseUrl(), own.getRerankingCohereApiKey(),
            fallback.baseUrl(), fallback.apiKey()));
      }
      case "answering" -> {
        var fallback = properties.answering().openaiCompatible();
        yield answer(Protocol.OPENAI, baseUrl, apiKey, stored(own.getAnsweringBaseUrl(), own.getAnsweringApiKey(),
            fallback.baseUrl(), fallback.apiKey()));
      }
      default -> ResponseEntity.badRequest().body(Map.of("error", "Unknown model type"));
    };
  }

  @PostMapping("/crates/{crateId}/evaluation/models")
  @ResponseBody
  ResponseEntity<Map<String, Object>> judge(@PathVariable UUID crateId,
      @RequestParam(defaultValue = "") String baseUrl, @RequestParam(defaultValue = "") String apiKey) {
    requireCustomEndpoints(crateId);
    var own = evaluation.current(crateId);
    return answer(Protocol.OPENAI, baseUrl, apiKey, new Stored(own.getJudgeBaseUrl(), own.getJudgeApiKey()));
  }

  /** {@code modelId} names the shared model being edited; without it the form adds a new one. */
  @PostMapping("/admin/models/available")
  @ResponseBody
  ResponseEntity<Map<String, Object>> shared(@RequestParam String target, @RequestParam(required = false) UUID modelId,
      @RequestParam(defaultValue = "") String baseUrl, @RequestParam(defaultValue = "") String apiKey) {
    administration.requireAdmin();
    Stored stored = sharedModels.all().stream().filter(m -> m.getId().equals(modelId)).findFirst()
        .map(m -> new Stored(m.getBaseUrl(), m.getApiKey())).orElse(new Stored(null, null));
    return answer("RERANKING".equals(target) ? Protocol.COHERE : Protocol.OPENAI, baseUrl, apiKey, stored);
  }

  private void requireCustomEndpoints(UUID crateId) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    if (!providers.allowCustomEndpoints(crateId))
      throw new org.springframework.security.access.AccessDeniedException("Custom endpoints are disabled by the administrator");
  }

  /** The crate's own endpoint, or the installation default it falls back to. */
  private static Stored stored(String url, String key, String defaultUrl, String defaultKey) {
    String effective = url == null || url.isBlank() ? defaultUrl : url;
    if (key != null && !key.isBlank()) return new Stored(effective, key);
    boolean isDefault = ModelCatalogService.normalize(effective).equals(ModelCatalogService.normalize(defaultUrl));
    return new Stored(effective, isDefault ? defaultKey : null);
  }

  private ResponseEntity<Map<String, Object>> answer(Protocol protocol, String baseUrl, String typedKey, Stored stored) {
    String key = typedKey;
    if (key.isBlank() && ModelCatalogService.normalize(baseUrl).equals(ModelCatalogService.normalize(stored.url())))
      key = stored.key();
    try {
      List<String> models = catalog.list(protocol, baseUrl, key);
      return ResponseEntity.ok(Map.of("models", models));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
  }
}
