package tech.wenisch.contextcrate.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.util.OutboundUserAgent;

/**
 * Asks a model endpoint which models it offers, so that configuration forms can suggest them. Error
 * messages are fixed texts: nothing the remote side answered is passed on except model names.
 */
@Service
public class ModelCatalogService {
  /** Which API the endpoint speaks; the base URL means what it means to the matching model client. */
  public enum Protocol { OPENAI, COHERE }

  static final int MAX_MODELS = 500, MAX_NAME_LENGTH = 300, MAX_BYTES = 2_000_000;
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final ObjectMapper mapper = new ObjectMapper();
  // Redirects are not followed, so the API key only ever reaches the host that was entered.
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
      .followRedirects(HttpClient.Redirect.NEVER).build();

  /** @throws IllegalArgumentException with a message the user can act on */
  public List<String> list(Protocol protocol, String baseUrl, String apiKey) {
    var request = HttpRequest.newBuilder(uri(protocol, baseUrl)).timeout(TIMEOUT).header("Accept", "application/json")
        .header("User-Agent", OutboundUserAgent.VALUE);
    if (apiKey != null && !apiKey.isBlank()) {
      try {
        request.header("Authorization", "Bearer " + apiKey.strip());
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("The API key contains characters that cannot be sent");
      }
    }
    var response = send(request.GET().build());
    int status = response.statusCode();
    if (status == 401 || status == 403) throw new IllegalArgumentException("The endpoint rejected the API key (" + status + ")");
    if (status != 200) throw new IllegalArgumentException("No model list at this URL (HTTP " + status + ")");
    return names(response.body());
  }

  /** Trailing slashes and surrounding blanks do not make two endpoint URLs different. */
  public static String normalize(String url) {
    return url == null ? "" : url.strip().replaceAll("/+$", "");
  }

  private static URI uri(Protocol protocol, String baseUrl) {
    String base = normalize(baseUrl);
    try {
      URI uri = URI.create(base + (protocol == Protocol.COHERE ? "/v1/models?endpoint=rerank" : "/models"));
      if (uri.getHost() != null && uri.getUserInfo() == null
          && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) return uri;
    } catch (IllegalArgumentException e) {
      // reported below
    }
    throw new IllegalArgumentException("Enter an http(s) endpoint URL first");
  }

  private HttpResponse<byte[]> send(HttpRequest request) {
    var pending = client.sendAsync(request,
        HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BYTES));
    try {
      // The request timeout ends with the response headers; this one also covers a stalling body.
      return pending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      pending.cancel(true);
      throw new IllegalArgumentException("The endpoint did not answer in time");
    } catch (ExecutionException e) {
      throw new IllegalArgumentException("Cannot read a model list from this endpoint");
    } catch (InterruptedException e) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw new IllegalArgumentException("The lookup was interrupted");
    }
  }

  /** Reads the OpenAI shape ({@code data[].id}) and the Cohere shape ({@code models[].name}). */
  private List<String> names(byte[] body) {
    JsonNode root;
    try {
      root = mapper.readTree(body);
    } catch (IOException e) {
      throw new IllegalArgumentException("The endpoint did not return a model list");
    }
    boolean openAi = root != null && root.path("data").isArray();
    if (!openAi && (root == null || !root.path("models").isArray()))
      throw new IllegalArgumentException("The endpoint did not return a model list");
    var names = new TreeSet<String>();
    for (JsonNode entry : root.path(openAi ? "data" : "models")) {
      String name = entry.path(openAi ? "id" : "name").asText("");
      if (!name.isBlank() && name.length() <= MAX_NAME_LENGTH) names.add(name);
    }
    return names.stream().limit(MAX_MODELS).toList();
  }
}
