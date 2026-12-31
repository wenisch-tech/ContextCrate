package tech.wenisch.contextcrate.config;

import java.net.http.HttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import tech.wenisch.contextcrate.util.InsecureSsl;

/**
 * Skips TLS certificate validation for OIDC issuer discovery (see {@link OidcClientConfig}), token exchange, and ID token JWKS
 * retrieval. Opt-in only, for identity providers behind an internal/self-signed CA.
 */
@Configuration
@ConditionalOnProperty(
    name = {"contextcrate.security.oidc.enabled", "contextcrate.security.oidc.trust-all-certificates"},
    havingValue = "true")
public class OidcTrustConfig {

  @Bean
  InsecureOidcHttpClients insecureOidcHttpClients() {
    HttpClient httpClient = HttpClient.newBuilder().sslContext(InsecureSsl.trustAllContext()).build();
    JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
    RestTemplate restTemplate = new RestTemplate(requestFactory);
    // Replacing the token client's RestClient must preserve Spring Security's OAuth converters.
    RestClient restClient = RestClient.builder()
        .requestFactory(requestFactory)
        .configureMessageConverters(converters -> {
          converters.addCustomConverter(new FormHttpMessageConverter());
          converters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter());
        })
        .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
        .build();
    return new InsecureOidcHttpClients(restTemplate, restClient);
  }

  @Bean
  JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory(InsecureOidcHttpClients insecure) {
    return clientRegistration -> {
      String issuerUri = clientRegistration.getProviderDetails().getIssuerUri();
      NimbusJwtDecoder decoder =
          NimbusJwtDecoder.withIssuerLocation(issuerUri).restOperations(insecure.restOperations()).build();
      decoder.setJwtValidator(
          JwtValidators.createDefaultWithValidators(new OidcIdTokenValidator(clientRegistration)));
      decoder.setClaimSetConverter(OidcIdTokenDecoderFactory.createDefaultClaimTypeConverter());
      return decoder;
    };
  }
}
