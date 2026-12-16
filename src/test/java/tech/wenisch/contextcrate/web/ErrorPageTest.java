package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Controller;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.GetMapping;
import tech.wenisch.contextcrate.domain.CrateIds;

/** Browser requests that fail have to end on the ContextCrate error page; API requests stay JSON. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:error-page;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
    "contextcrate.embeddings.enabled=false",
    "contextcrate.artifacts.path=target/error-page-data/artifacts",
    "contextcrate.index.path=target/error-page-data/index"})
@ActiveProfiles("standalone")
@Import(ErrorPageTest.Broken.class)
class ErrorPageTest {
  @TestConfiguration
  static class Broken {
    @Controller
    static class BrokenController {
      @GetMapping("/test-broken")
      String broken() { throw new UnsupportedOperationException("boom-detail"); }
    }
  }

  @LocalServerPort int port;
  private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

  private HttpRequest.Builder request(String path, String accept) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Accept", accept)
        .header("Authorization", "Basic " + Base64.getEncoder()
            .encodeToString("admin@contextcrate.local:admin".getBytes(StandardCharsets.UTF_8)));
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> page(String path) throws Exception {
    return send(request(path, "text/html"));
  }

  private static void assertErrorPage(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(response.body()).contains("Copy details", "Back to main page", "Reference: ").doesNotContain("Whitelabel");
  }

  @Test
  void anUnexpectedFailureShowsTheDetailsToAnAdministrator() throws Exception {
    var response = page("/test-broken");

    assertErrorPage(response, 500);
    assertThat(response.body()).contains("GET /test-broken", "UnsupportedOperationException: boom-detail");
  }

  @Test
  void unknownPagesAndItemsAreNotFound() throws Exception {
    assertErrorPage(page("/no-such-page"), 404);
    assertErrorPage(page("/crates/" + CrateIds.LEGACY + "/documents/" + UUID.randomUUID()), 404);
  }

  @Test
  void rejectedInputAndAMissingFormTokenAreExplained() throws Exception {
    String path = "/crates/" + CrateIds.LEGACY + "/extractions";
    String body = "name=broken&type=REGEX&pattern=%28";
    var withoutToken = send(request(path + "/rules", "text/html")
        .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)));
    assertErrorPage(withoutToken, 403);

    var token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page(path).body());
    assertThat(token.find()).isTrue();
    var rejected = send(request(path + "/rules", "text/html")
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(body + "&_csrf=" + URLEncoder.encode(token.group(1), StandardCharsets.UTF_8))));
    assertErrorPage(rejected, 400);
  }

  @Test
  void apiErrorsStayJson() throws Exception {
    var response = send(request("/api/v1/crates/" + CrateIds.LEGACY + "/no-such-thing", "application/json"));

    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).contains("json"));

    var denied = send(request("/api/v1/crates/" + UUID.randomUUID() + "/sources", "application/json"));
    assertThat(denied.statusCode()).isEqualTo(403);
    assertThat(denied.body()).contains("Access denied").doesNotContain("Copy details");
  }
}
