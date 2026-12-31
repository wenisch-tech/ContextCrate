package tech.wenisch.contextcrate.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;

class LazyClientRegistrationRepositoryTest {
  private final ClientRegistration registration = ClientRegistration.withRegistrationId("keycloak").clientId("c")
      .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri("{baseUrl}/x")
      .authorizationUri("http://a").tokenUri("http://t").build();
  private final AtomicInteger calls = new AtomicInteger();

  private Function<String, ClientRegistration> providerUpAfter(int failures) {
    return id -> {
      if (calls.incrementAndGet() <= failures) throw new IllegalStateException("unreachable");
      return registration;
    };
  }

  @Test
  void aProviderThatComesBackIsUsedAndThenNotAskedAgain() {
    var repository = new LazyClientRegistrationRepository(providerUpAfter(1), Duration.ZERO, Duration.ofSeconds(10));

    assertThat(repository.findByRegistrationId("keycloak")).isNull();
    assertThat(repository.findByRegistrationId("keycloak")).isSameAs(registration);
    assertThat(repository.findByRegistrationId("keycloak")).isSameAs(registration);
    assertThat(calls).hasValue(2);
  }

  @Test
  void aFailureIsNotRepeatedForEveryRequest() {
    var repository = new LazyClientRegistrationRepository(providerUpAfter(1), Duration.ofHours(1), Duration.ofSeconds(10));

    assertThat(repository.findByRegistrationId("keycloak")).isNull();
    assertThat(repository.findByRegistrationId("keycloak")).isNull();
    assertThat(calls).hasValue(1);
  }

  @Test
  void aSilentProviderKeepsNobodyWaitingAndIsUsedOnceItAnswers() throws Exception {
    var answer = new CountDownLatch(1);
    var repository = new LazyClientRegistrationRepository(id -> {
      calls.incrementAndGet();
      try {
        answer.await();
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
      return registration;
    }, Duration.ofHours(1), Duration.ofMillis(50));

    assertThat(repository.findByRegistrationId("keycloak")).isNull();
    assertThat(repository.findByRegistrationId("keycloak")).isNull();
    answer.countDown();
    var until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (repository.findByRegistrationId("keycloak") == null && System.nanoTime() < until) Thread.sleep(10);

    assertThat(repository.findByRegistrationId("keycloak")).isSameAs(registration);
    assertThat(calls).hasValue(1);
  }
}
