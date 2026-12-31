package tech.wenisch.contextcrate.config;

import java.util.*;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.user.OAuth2UserAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.ObjectProvider;
import tech.wenisch.contextcrate.domain.AppUser;
import tech.wenisch.contextcrate.repository.AppUserRepository;
import tech.wenisch.contextcrate.service.OnboardingService;

/** Creates local accounts for OIDC users and maps Keycloak's ContextCrate_Admin role. */
@Service
public class KeycloakOidcUserService implements OAuth2UserService<OidcUserRequest, OidcUser> {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(KeycloakOidcUserService.class);
  static final String ADMIN_ROLE = "ContextCrate_Admin";
  private final AppUserRepository users;
  private final ObjectProvider<OnboardingService> onboarding;

  private ObjectProvider<tech.wenisch.contextcrate.role.RoleService> roles;
  private List<String> additionalRoleClaims = List.of();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setRoles(ObjectProvider<tech.wenisch.contextcrate.role.RoleService> roles,
      @org.springframework.beans.factory.annotation.Value("${contextcrate.security.oidc.additional-role-claims:}") List<String> additionalRoleClaims) {
    this.roles = roles;
    this.additionalRoleClaims = additionalRoleClaims.stream().map(String::strip).filter(name -> !name.isEmpty()).toList();
  }

  public KeycloakOidcUserService(AppUserRepository users, ObjectProvider<OnboardingService> onboarding) {
    this.users = users; this.onboarding = onboarding;
  }

  @Override
  @Transactional
  public OidcUser loadUser(OidcUserRequest request) {
    // The ID token was signature- and claim-validated by Spring Security before this service is
    // invoked. Keycloak deployments commonly disable the UserInfo endpoint, so do not make a
    // second request for the same identity data here.
    Map<String, Object> claims = new LinkedHashMap<>(request.getIdToken().getClaims());
    String identifier = identifier(claims);
    Optional<AppUser> existing = users.findByEmailIgnoreCase(identifier);
    AppUser user = existing.orElseGet(() -> new AppUser(UUID.randomUUID(), identifier, "{noop}oidc", "USER", false));
    if (!user.isEnabled())
      throw new OAuth2AuthenticationException(new OAuth2Error("access_denied", "This account is disabled", null));
    // The identity provider takes back only what it gave: administrators appointed in ContextCrate
    // keep their role, and so does the last one, without whom nobody could manage the installation.
    boolean admin = "ADMIN".equals(user.getRole());
    if (hasContextCrateAdminRole(claims)) {
      if (!admin) user.adminFromOidc();
      admin = true;
    } else if (admin && user.isAdminFromOidc()) {
      if (anotherAdminExists(user)) {
        user.role("USER");
        admin = false;
      } else log.warn("User {} keeps the administrator role although the identity provider no longer grants it: there is no other enabled administrator", user.getId());
    }
    // Flushed: the roles are written with plain SQL and refer to the user.
    users.saveAndFlush(user);
    if (existing.isEmpty()) onboarding.ifAvailable(service -> service.applyToNewUser(user));

    // Every login replaces the roles that came from the identity provider; those an administrator assigned stay.
    if (roles != null) roles.ifAvailable(service -> service.synchronize(user.getId(), roleValues(claims, additionalRoleClaims)));

    Set<GrantedAuthority> authorities = new LinkedHashSet<>();
    // The local user model identifies users by its email field. Give the OIDC principal the same
    // stable name when Keycloak supplied preferred_username instead of an email address.
    if (stringClaim(claims, "email") == null) claims.put("email", identifier);
    authorities.add(new OAuth2UserAuthority(claims));
    authorities.add(new SimpleGrantedAuthority(admin ? "ROLE_ADMIN" : "ROLE_USER"));
    return new DefaultOidcUser(authorities, request.getIdToken(), new OidcUserInfo(claims), "email");
  }

  private boolean anotherAdminExists(AppUser user) {
    return users.findAll().stream().anyMatch(u -> !u.getId().equals(user.getId()) && "ADMIN".equals(u.getRole()) && u.isEnabled());
  }

  static boolean hasContextCrateAdminRole(Map<String, Object> claims) {
    return roles(claims).stream().anyMatch(ADMIN_ROLE::equalsIgnoreCase);
  }

  /** Role and group names a role can be mapped to. An additional claim may be a path such as {@code realm.teams}. */
  static Set<String> roleValues(Map<String, Object> claims, List<String> additionalClaims) {
    Set<String> result = roles(claims);
    addRoles(result, claims.get("groups"));
    for (String name : additionalClaims) {
      // A claim may contain dots itself, such as a namespaced "https://example.com/roles".
      Object value = claims.get(name);
      if (value == null) {
        value = claims;
        for (String part : name.split("\\.")) value = value instanceof Map<?, ?> map ? map.get(part) : null;
      }
      if (value instanceof String text && !text.isBlank()) result.add(text); else addRoles(result, value);
    }
    return result;
  }

  static String identifier(Map<String, Object> claims) {
    String email = stringClaim(claims, "email");
    if (email != null) return email;
    String username = stringClaim(claims, "preferred_username");
    if (username != null) return username;
    throw new IllegalArgumentException(
        "OIDC provider did not supply an email or preferred_username claim");
  }

  private static String stringClaim(Map<String, Object> claims, String name) {
    Object value = claims.get(name);
    return value instanceof String text && !text.isBlank() ? text.trim() : null;
  }

  @SuppressWarnings("unchecked")
  private static Set<String> roles(Map<String, Object> claims) {
    Set<String> result = new HashSet<>();
    addRoles(result, claims.get("roles"));
    if (claims.get("realm_access") instanceof Map<?, ?> realm) addRoles(result, realm.get("roles"));
    if (claims.get("resource_access") instanceof Map<?, ?> resources)
      resources.values().forEach(value -> {
        if (value instanceof Map<?, ?> client) addRoles(result, client.get("roles"));
      });
    return result;
  }

  private static void addRoles(Set<String> target, Object roles) {
    if (roles instanceof Collection<?> values)
      values.stream().filter(String.class::isInstance).map(String.class::cast).forEach(target::add);
  }
}
