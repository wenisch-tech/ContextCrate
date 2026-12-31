package tech.wenisch.contextcrate.config;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import tech.wenisch.contextcrate.domain.AppUser;
import tech.wenisch.contextcrate.repository.AppUserRepository;
import tech.wenisch.contextcrate.repository.CrateMemberRepository;
import tech.wenisch.contextcrate.domain.*;

@Configuration
public class SecurityConfig {
  private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);
  @Bean
  PasswordEncoder passwordEncoder() {
    return PasswordEncoderFactories.createDelegatingPasswordEncoder();
  }

  @Bean
  UserDetailsService userDetailsService(AppUserRepository users) {
    return username -> {
      var user =
          users
              .findByEmailIgnoreCase(username)
              .orElseThrow(() -> new UsernameNotFoundException(username));
      return User.withUsername(user.getEmail())
          .password(user.getPasswordHash())
          .roles(user.getRole())
          .disabled(!user.isEnabled())
          .build();
    };
  }

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http, ApiKeyAuthenticationFilter apiKeys,
      tech.wenisch.contextcrate.mcp.McpCrateAccessFilter mcpCrateAccess,
      AppUserRepository users, KeycloakOidcUserService oidcUsers,
      ObjectProvider<InsecureOidcHttpClients> insecureOidc,
      ObjectProvider<ClientRegistrationRepository> clientRegistrations,
      @Value("${contextcrate.security.oidc.enabled:false}") boolean oidcEnabled)
      throws Exception {
    HttpSecurity security = http.authorizeHttpRequests(
            a ->
                a.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR).permitAll()
                    .requestMatchers("/css/**", "/js/**", "/img/**", "/fonts/**", "/actuator/health/**", "/feedback/**")
                    .permitAll()
                    // With any query: form login alone would not let /login?oidcError through, and its message would be lost.
                    .requestMatchers("/login", "/logged-out").permitAll()
                    // Metrics carry crate names, document titles and URIs across all crates.
                    .requestMatchers("/actuator/prometheus", "/actuator/metrics/**")
                    .hasRole("ADMIN")
                    .anyRequest()
                    .authenticated())
        .addFilterBefore(apiKeys, UsernamePasswordAuthenticationFilter.class)
        // Inside the chain so a denial becomes the API's 403 rather than a server error.
        .addFilterAfter(mcpCrateAccess,
            org.springframework.security.web.access.intercept.AuthorizationFilter.class)
        .formLogin(f -> f.loginPage("/login").successHandler((request,response,authentication)->{
          boolean required=users.findByEmailIgnoreCase(authentication.getName())
              .map(AppUser::isPasswordChangeRequired).orElse(false);
          response.sendRedirect(required?"/change-password":"/");
        }).permitAll())
        .logout(l -> l.logoutSuccessUrl("/logged-out"))
        .httpBasic(c -> {})
        .exceptionHandling(
            e ->
                e.defaultAuthenticationEntryPointFor(
                        apiAuthenticationEntryPoint(),
                        PathPatternRequestMatcher.withDefaults().matcher("/api/v1/**"))
                    .defaultAccessDeniedHandlerFor(
                        apiAccessDeniedHandler(),
                        PathPatternRequestMatcher.withDefaults().matcher("/api/v1/**"))
                    // Without a second entry Spring would use the API's JSON answer for the pages too.
                    .defaultAccessDeniedHandlerFor(
                        new org.springframework.security.web.access.AccessDeniedHandlerImpl(),
                        org.springframework.security.web.util.matcher.AnyRequestMatcher.INSTANCE))
        .csrf(c -> c.ignoringRequestMatchers("/api/v1/**"));
    if (oidcEnabled)
      security.oauth2Login(o -> {
        // Spring selects its OAuth2/OIDC authentication provider from the requested scopes.
        // Normalize before authorization so openid also causes Spring to generate/validate nonce.
        o.clientRegistrationRepository(new OidcClientRegistrationRepository(clientRegistrations.getObject()));
        // While the registration cannot be loaded, the button leads back with the error instead of to an error page.
        o.withObjectPostProcessor(new ObjectPostProcessor<OAuth2AuthorizationRequestRedirectFilter>() {
          @Override
          public <F extends OAuth2AuthorizationRequestRedirectFilter> F postProcess(F filter) {
            filter.setAuthenticationFailureHandler((request, response, exception) -> {
              log.warn("OIDC login cannot start: {}", exception.getMessage());
              response.sendRedirect("/login?oidcError");
            });
            return filter;
          }
        });
        o.loginPage("/login")
            .failureHandler((request, response, exception) -> {
              log.warn("OIDC login failed: {}", exception.getMessage());
              response.sendRedirect("/login?oidcError");
            })
            .userInfoEndpoint(u -> u.oidcUserService(oidcUsers));
        insecureOidc.ifAvailable(insecure -> {
          var tokenResponseClient = new RestClientAuthorizationCodeTokenResponseClient();
          tokenResponseClient.setRestClient(insecure.restClient());
          o.tokenEndpoint(t -> t.accessTokenResponseClient(tokenResponseClient));
        });
      });
    return security.build();
  }

  /**
   * Answers unauthenticated API requests with 401 instead of the form-login redirect. Without this
   * an API or MCP client receives a 302 to an HTML sign-in page and cannot tell that its credential
   * was missing or rejected.
   */
  private static AuthenticationEntryPoint apiAuthenticationEntryPoint() {
    return (request, response, exception) -> {
      response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      response.setHeader("WWW-Authenticate", "Bearer realm=\"ContextCrate\"");
      response.setContentType("application/json;charset=UTF-8");
      response.getWriter().write("{\"error\":\"Authentication required\"}");
    };
  }

  /** Answers an authorization failure on the API with 403 and JSON rather than an HTML page. */
  private static AccessDeniedHandler apiAccessDeniedHandler() {
    return (request, response, exception) -> {
      response.setStatus(HttpServletResponse.SC_FORBIDDEN);
      response.setContentType("application/json;charset=UTF-8");
      response.getWriter().write("{\"error\":\"Access denied\"}");
    };
  }

  @Bean
  CommandLineRunner initializeAdmin(
      AppUserRepository users, CrateMemberRepository members, tech.wenisch.contextcrate.repository.CrateRepository crates, PasswordEncoder encoder,
      ContextCrateProperties properties) {
    return args -> {
      AppUser admin;
      if (users.count() == 0)
        admin = users.save(
            new AppUser(
                UUID.randomUUID(),
                properties.security().initialAdminEmail(),
                encoder.encode(properties.security().initialAdminPassword())));
      else admin=users.findByEmailIgnoreCase(properties.security().initialAdminEmail())
          .orElseGet(()->users.findAll().stream().filter(u->"ADMIN".equals(u.getRole())).findFirst().orElseThrow());
      // The legacy crate may have been deleted; only add the membership while it still exists.
      if (crates.existsById(CrateIds.LEGACY) && members.findByCrateIdAndUserId(CrateIds.LEGACY,admin.getId()).isEmpty())
        members.save(new CrateMember(CrateIds.LEGACY,admin.getId(),CrateMember.Role.OWNER,admin.getId()));
    };
  }
}
