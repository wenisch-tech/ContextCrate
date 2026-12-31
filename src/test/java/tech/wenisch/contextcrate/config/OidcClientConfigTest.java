package tech.wenisch.contextcrate.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class OidcClientConfigTest {
  private static final String REGISTRATION = "spring.security.oauth2.client.registration.";

  @Test
  void onlyTheSoleSignInRegistrationMayBeGoneToDirectly() {
    var environment = new MockEnvironment();
    assertThat(OidcClientConfig.isOnlyProvider(environment)).isFalse();

    environment.setProperty(REGISTRATION + "keycloak.client-id", "a");
    assertThat(OidcClientConfig.isOnlyProvider(environment)).isTrue();

    environment.setProperty(REGISTRATION + "other.client-id", "b");
    assertThat(OidcClientConfig.isOnlyProvider(environment)).isFalse();
  }
}
