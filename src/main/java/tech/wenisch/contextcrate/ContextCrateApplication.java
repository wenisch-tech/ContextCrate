package tech.wenisch.contextcrate;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.EnableAsync;

@EnableAsync
@EnableScheduling
@ConfigurationPropertiesScan
// ContextCrate registers its OAuth2 clients itself (OidcClientConfig): Boot's version fails the start when the provider does.
@SpringBootApplication(excludeName = {
    "org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration",
    "org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration"})
public class ContextCrateApplication {
  public static void main(String[] args) {
    SpringApplication.run(ContextCrateApplication.class, args);
  }
}
