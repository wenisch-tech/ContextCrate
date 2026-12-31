package tech.wenisch.contextcrate.config;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientProperties;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientPropertiesMapper;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;

/**
 * The client registrations from {@code spring.security.oauth2.client.*}. Spring Boot's own autoconfiguration is switched off
 * (see the application class): it contacts the identity provider while the application starts and stops it on any failure.
 */
@Configuration
@ConditionalOnProperty(name = "contextcrate.security.oidc.enabled", havingValue = "true")
public class OidcClientConfig {
  private static final Logger log = LoggerFactory.getLogger(OidcClientConfig.class);
  static final String REGISTRATION = "keycloak";
  private static final Duration RETRY_AFTER = Duration.ofSeconds(30);
  private static final Duration PATIENCE = Duration.ofSeconds(5);

  @Bean
  ClientRegistrationRepository clientRegistrationRepository(Environment environment, ObjectProvider<InsecureOidcHttpClients> insecure) {
    return new LazyClientRegistrationRepository(id -> registration(environment, insecure.getIfAvailable(), id), RETRY_AFTER, PATIENCE);
  }

  /** Tries the provider once after the start, so that a mistake shows in the log before anybody signs in. */
  @Bean
  ApplicationListener<ApplicationReadyEvent> oidcStartupCheck(ClientRegistrationRepository registrations, Environment environment) {
    return event -> Thread.ofVirtual().name("oidc-startup-check").start(() -> {
      if (environment.getProperty("contextcrate.security.oidc.auto-login", Boolean.class, false) && !isOnlyProvider(environment))
        log.warn("Automatic sign-in needs spring.security.oauth2.client.registration.{} to be the only registration; it is not applied",
            REGISTRATION);
      if (registrations.findByRegistrationId(REGISTRATION) == null && !configured(environment))
        log.warn("Single sign-on is enabled, but there is no spring.security.oauth2.client.registration.{}", REGISTRATION);
    });
  }

  /**
   * Whether the sign-in button's registration is the only one configured, so that there is nothing to choose and the sign-in
   * page may be skipped.
   */
  public static boolean isOnlyProvider(Environment environment) {
    try {
      return properties(environment).getRegistration().keySet().equals(Set.of(REGISTRATION));
    } catch (RuntimeException unreadable) {
      return false; // the repository has logged why
    }
  }

  private static boolean configured(Environment environment) {
    try {
      return properties(environment).getRegistration().containsKey(REGISTRATION);
    } catch (RuntimeException unreadable) {
      return true; // the repository has logged why
    }
  }

  private static OAuth2ClientProperties properties(Environment environment) {
    return Binder.get(environment).bind("spring.security.oauth2.client", OAuth2ClientProperties.class).orElseGet(OAuth2ClientProperties::new);
  }

  @SuppressWarnings("unchecked")
  private static ClientRegistration registration(Environment environment, InsecureOidcHttpClients insecure, String id) {
    OAuth2ClientProperties all;
    try {
      all = properties(environment);
    } catch (RuntimeException unreadable) {
      if (!REGISTRATION.equals(id)) return null;
      throw unreadable;
    }
    OAuth2ClientProperties.Registration registration = all.getRegistration().get(id);
    if (registration == null) return null;
    if (insecure == null) {
      // As Spring Boot builds it, but only this registration, so that another broken one does not matter.
      var one = new OAuth2ClientProperties();
      one.getRegistration().put(id, registration);
      one.getProvider().putAll(all.getProvider());
      return new OAuth2ClientPropertiesMapper(one).asClientRegistrations().get(id);
    }
    String providerId = registration.getProvider() != null ? registration.getProvider() : id;
    OAuth2ClientProperties.Provider provider = all.getProvider().get(providerId);
    if (provider == null || provider.getIssuerUri() == null)
      throw new IllegalStateException("contextcrate.security.oidc.trust-all-certificates requires an issuer-uri for registration '" + id + "'");
    String issuer = provider.getIssuerUri();
    String discoveryUrl = (issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer) + "/.well-known/openid-configuration";
    Map<String, Object> metadata = insecure.restOperations().getForObject(discoveryUrl, Map.class);
    return ClientRegistrations.fromOidcConfiguration(metadata)
        .registrationId(id)
        .clientId(registration.getClientId())
        .clientSecret(registration.getClientSecret())
        .clientName(registration.getClientName() != null ? registration.getClientName() : id)
        .scope(OidcClientRegistrationRepository.scopes(registration.getScope()))
        .build();
  }
}
