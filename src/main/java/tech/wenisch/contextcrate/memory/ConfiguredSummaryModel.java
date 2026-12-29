package tech.wenisch.contextcrate.memory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider;
import tech.wenisch.contextcrate.config.CrateContext;
import tech.wenisch.contextcrate.util.OutboundUserAgent;
import tools.jackson.databind.json.JsonMapper;

/**
 * The summary model of a crate: its own OpenAI-compatible endpoint when one is configured, otherwise the crate's
 * answer model.
 */
@Component
public class ConfiguredSummaryModel implements SummaryModel {
  static final int MAX_OUTPUT_TOKENS = 2_000;
  private final MemorySummarySettingsService settings;
  private final AnswerGenerationProvider answerModel;
  private final JsonMapper mapper = JsonMapper.builder().build();
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

  public ConfiguredSummaryModel(MemorySummarySettingsService settings, AnswerGenerationProvider answerModel) {
    this.settings = settings;
    this.answerModel = answerModel;
  }

  @Override
  public String complete(UUID crateId, String system, String user) throws Exception {
    var config = settings.model(crateId);
    if (config == null) {
      try (var ignored = CrateContext.use(crateId)) {
        if (!answerModel.available()) throw new IllegalStateException("No summary model and no answer model is configured");
        return answerModel.complete(List.of(new AnswerGenerationProvider.Message("system", system),
            new AnswerGenerationProvider.Message("user", user)), 0.0, MAX_OUTPUT_TOKENS);
      }
    }
    var request = HttpRequest.newBuilder(URI.create(config.baseUrl().replaceAll("/+$", "") + "/chat/completions"))
        .timeout(Duration.ofSeconds(config.timeoutSeconds())).header("Content-Type", "application/json")
        .header("User-Agent", OutboundUserAgent.VALUE);
    if (config.apiKey() != null && !config.apiKey().isBlank()) request.header("Authorization", "Bearer " + config.apiKey());
    var body = Map.of("model", config.model(), "stream", false, "temperature", 0, "max_tokens", MAX_OUTPUT_TOKENS,
        "messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
    var response = client.send(request.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
        HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() / 100 != 2) throw new IllegalStateException("The summary model returned HTTP " + response.statusCode());
    var content = mapper.readTree(response.body()).path("choices").path(0).path("message").path("content");
    if (content.isMissingNode() || content.isNull()) throw new IllegalStateException("The summary model returned no content");
    return content.asString();
  }

  @Override
  public String name(UUID crateId) {
    var config = settings.model(crateId);
    return config != null ? config.model() : answerModel.model();
  }
}
