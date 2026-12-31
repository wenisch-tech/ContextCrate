package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

class LoginPageTest {
  private static String loginPage(int port, String query) throws Exception {
    var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/login" + query)).build(),
        HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    return response.body();
  }

  private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Accept", "text/html").build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String location(HttpResponse<?> response) {
    assertThat(response.statusCode()).isEqualTo(302);
    return response.headers().firstValue("Location").orElseThrow();
  }

  private static final String COMMON = "contextcrate.embeddings.enabled=false";

  @Nested
  @ActiveProfiles("standalone")
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {COMMON,
      "spring.datasource.url=jdbc:h2:mem:login-local;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/login-local/artifacts", "contextcrate.index.path=target/login-local/index",
      // Set by the environment variables of the same name; ignored because OIDC is off.
      "CONTEXTCRATE_SECURITY_OIDC_HIDE_LOCAL_LOGIN=true"})
  class WithoutOidc {
    @LocalServerPort int port;

    @Test
    void theFormStaysAndThereIsNoSingleSignOnButton() throws Exception {
      assertThat(loginPage(port, "")).contains("name=\"password\"", "admin@contextcrate.local").doesNotContain("/oauth2/authorization/");
    }
  }

  @Nested
  @ActiveProfiles("standalone")
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {COMMON,
      "spring.datasource.url=jdbc:h2:mem:login-oidc;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/login-oidc/artifacts", "contextcrate.index.path=target/login-oidc/index",
      "CONTEXTCRATE_SECURITY_OIDC_ENABLED=true", "CONTEXTCRATE_SECURITY_OIDC_HIDE_LOCAL_LOGIN=true",
      "CONTEXTCRATE_SECURITY_OIDC_BUTTON_LABEL=Sign in with <Company> SSO",
      // Every endpoint is given, so no identity provider has to run.
      "spring.security.oauth2.client.registration.keycloak.client-id=contextcrate",
      "spring.security.oauth2.client.registration.keycloak.client-secret=secret",
      "spring.security.oauth2.client.registration.keycloak.authorization-grant-type=authorization_code",
      "spring.security.oauth2.client.registration.keycloak.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
      "spring.security.oauth2.client.registration.keycloak.scope=openid,email",
      "spring.security.oauth2.client.provider.keycloak.authorization-uri=http://127.0.0.1:1/auth",
      "spring.security.oauth2.client.provider.keycloak.token-uri=http://127.0.0.1:1/token",
      "spring.security.oauth2.client.provider.keycloak.jwk-set-uri=http://127.0.0.1:1/jwks",
      "spring.security.oauth2.client.provider.keycloak.user-name-attribute=email"})
  class OidcOnly {
    @LocalServerPort int port;

    @Test
    void onlyTheRenamedButtonIsOffered() throws Exception {
      assertThat(loginPage(port, ""))
          .contains("href=\"/oauth2/authorization/keycloak\"", ">Sign in with &lt;Company&gt; SSO</a>", "btn-primary")
          .doesNotContain("name=\"password\"", "admin@contextcrate.local", "Sign in with Keycloak");
      assertThat(loginPage(port, "?oidcError")).contains("Single sign-on failed").doesNotContain("Keycloak sign-in");
    }
  }

  /** Nothing listens at the issuer: the application has to start all the same. */
  @Nested
  @ActiveProfiles("standalone")
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {COMMON,
      "spring.datasource.url=jdbc:h2:mem:login-broken;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/login-broken/artifacts", "contextcrate.index.path=target/login-broken/index",
      "CONTEXTCRATE_SECURITY_OIDC_ENABLED=true", "CONTEXTCRATE_SECURITY_OIDC_HIDE_LOCAL_LOGIN=true",
      "CONTEXTCRATE_SECURITY_OIDC_AUTO_LOGIN=true",
      "spring.security.oauth2.client.registration.keycloak.client-id=contextcrate",
      "spring.security.oauth2.client.provider.keycloak.issuer-uri=http://127.0.0.1:1/realms/none"})
  class UnreachableProvider {
    @LocalServerPort int port;

    @Test
    void theApplicationRunsAndTheFormComesBack() throws Exception {
      assertThat(loginPage(port, "")).contains("Single sign-on is not available", "name=\"password\"", "/oauth2/authorization/keycloak")
          .doesNotContain("admin@contextcrate.local");
      var client = HttpClient.newHttpClient();
      var start = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/oauth2/authorization/keycloak")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertThat(start.statusCode()).isEqualTo(302);
      assertThat(start.headers().firstValue("Location").orElseThrow()).endsWith("/login?oidcError");
      var health = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertThat(health.statusCode()).isEqualTo(200);
    }
  }

  @Nested
  @ActiveProfiles("standalone")
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {COMMON,
      "spring.datasource.url=jdbc:h2:mem:login-auto;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "contextcrate.artifacts.path=target/login-auto/artifacts", "contextcrate.index.path=target/login-auto/index",
      "CONTEXTCRATE_SECURITY_OIDC_ENABLED=true", "CONTEXTCRATE_SECURITY_OIDC_AUTO_LOGIN=true",
      "spring.security.oauth2.client.registration.keycloak.client-id=contextcrate",
      "spring.security.oauth2.client.registration.keycloak.authorization-grant-type=authorization_code",
      "spring.security.oauth2.client.registration.keycloak.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
      "spring.security.oauth2.client.provider.keycloak.authorization-uri=http://127.0.0.1:1/auth",
      "spring.security.oauth2.client.provider.keycloak.token-uri=http://127.0.0.1:1/token"})
  class AutomaticSignIn {
    @LocalServerPort int port;

    @Test
    void theSignInPageIsSkippedUnlessSomethingFailedOrTheLocalFormIsAskedFor() throws Exception {
      var client = HttpClient.newHttpClient();
      assertThat(location(get(client, port, "/"))).endsWith("/login");
      assertThat(location(get(client, port, "/login"))).endsWith("/oauth2/authorization/keycloak");
      for (String query : new String[] {"?oidcError", "?error", "?local"})
        assertThat(loginPage(port, query)).contains("name=\"password\"", "/oauth2/authorization/keycloak");
    }

    @Test
    void signingOutLeadsToAPageThatStays() throws Exception {
      var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
      var csrf = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(get(client, port, "/login?local").body());
      assertThat(csrf.find()).isTrue();
      var logout = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/logout"))
          .header("Content-Type", "application/x-www-form-urlencoded")
          .header("Accept", "text/html")
          .POST(HttpRequest.BodyPublishers.ofString("_csrf=" + csrf.group(1))).build(), HttpResponse.BodyHandlers.ofString());
      assertThat(location(logout)).endsWith("/logged-out");

      var page = get(client, port, "/logged-out");
      assertThat(page.statusCode()).isEqualTo(200);
      assertThat(page.body()).contains("You are signed out", "href=\"/login\"", "href=\"/login?local\"");
    }
  }
}
