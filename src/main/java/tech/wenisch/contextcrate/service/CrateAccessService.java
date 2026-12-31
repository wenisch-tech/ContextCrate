package tech.wenisch.contextcrate.service;

import java.time.Instant;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.security.ApiKeyPrincipal;

@Service
public class CrateAccessService {
  private final AppUserRepository users;
  private final CrateMemberRepository members;
  private final AdminElevationRepository elevations;
  private final AuditLogRepository audits;
  private final CrateRepository crates;

  public CrateAccessService(
      AppUserRepository users, CrateMemberRepository members, AdminElevationRepository elevations,
      AuditLogRepository audits, CrateRepository crates) {
    this.users = users; this.members = members; this.elevations = elevations;this.audits=audits;
    this.crates=crates;
  }

  private tech.wenisch.contextcrate.role.PermissionService permissions;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPermissions(tech.wenisch.contextcrate.role.PermissionService permissions) { this.permissions = permissions; }

  public AppUser currentUser() {
    Authentication auth = authentication();
    AppUser user = auth.getPrincipal() instanceof ApiKeyPrincipal key && key.personal()
        ? users.findById(key.userId()).orElseThrow(() -> new AccessDeniedException("Unknown API-key user"))
        : users.findByEmailIgnoreCase(auth.getName())
            .orElseThrow(() -> new AccessDeniedException("No application user for principal"));
    // A session that was open when the account was disabled ends here.
    if (!user.isEnabled()) throw new AccessDeniedException("This account is disabled");
    return user;
  }

  /** The signed-in user, or empty for a crate's API key, which belongs to nobody. */
  public Optional<UUID> callingUser() {
    if (authentication().getPrincipal() instanceof ApiKeyPrincipal key && !key.personal()) return Optional.empty();
    return Optional.of(currentUser().getId());
  }

  /** The crates a user reaches through a role rather than as a member. Computed, so it ends with the role. */
  private Map<UUID, CrateMember.Role> roleCrates(AppUser user) {
    return permissions == null ? Map.of() : permissions.roleCrates(user);
  }

  /** The user's access to a crate: the membership or what a role grants, whichever is higher. */
  public Optional<CrateMember> membership(UUID crateId) {
    AppUser user = currentUser();
    return Optional.ofNullable(higher(members.findByCrateIdAndUserId(crateId, user.getId()).orElse(null),
        crateId, user.getId(), roleCrates(user).get(crateId)));
  }

  private static CrateMember higher(CrateMember member, UUID crateId, UUID userId, CrateMember.Role granted) {
    if (granted == null || member != null && member.getRole().includes(granted)) return member;
    return new CrateMember(crateId, userId, granted, null);
  }

  public List<CrateMember> memberships() {
    Authentication auth = authentication();
    if (auth.getPrincipal() instanceof ApiKeyPrincipal key && !key.personal()) return List.of();
    AppUser user = currentUser();
    var direct = members.findByUserId(user.getId());
    var granted = roleCrates(user);
    if (granted.isEmpty()) return direct;
    var result = new LinkedHashMap<UUID, CrateMember>();
    for (CrateMember member : direct) result.put(member.getCrateId(), member);
    granted.forEach((crateId, role) -> result.put(crateId, higher(result.get(crateId), crateId, user.getId(), role)));
    return List.copyOf(result.values());
  }

  public CrateMember.Role require(UUID crateId, CrateMember.Role required) {
    Authentication auth = authentication();
    if (auth.getPrincipal() instanceof ApiKeyPrincipal key && !key.personal()) {
      if (!crateId.equals(key.crateId()) || !key.crateRole().includes(required))
        throw new AccessDeniedException("API key cannot access this crate");
      return key.crateRole();
    }
    AppUser user = currentUser();
    Optional<CrateMember> membership = members.findByCrateIdAndUserId(crateId, user.getId());
    if (membership.isPresent() && membership.get().getRole().includes(required))
      return membership.get().getRole();
    CrateMember.Role granted = roleCrates(user).get(crateId);
    if (granted != null && granted.includes(required)) return granted;
    if ("ADMIN".equals(user.getRole())) {
      var active=elevations.findByAdminUserIdAndCrateIdAndEndedAtIsNullAndExpiresAtAfter(
          user.getId(), crateId, Instant.now());
      if(!active.isEmpty()){
        audits.save(new AuditLog(crateId,user.getEmail(),"ADMIN_ELEVATED_ACCESS",
            active.getFirst().getId().toString(),"requiredRole="+required));
      return CrateMember.Role.OWNER;
      }
    }
    throw new AccessDeniedException("Insufficient crate access");
  }

  public boolean isAdmin() { return "ADMIN".equals(currentUser().getRole()); }

  public CrateMember.Role requireMutable(UUID crateId, CrateMember.Role required) {
    CrateMember.Role granted = require(crateId, required);
    crates.findById(crateId).orElseThrow().requireActive();
    return granted;
  }

  public Optional<AdminElevation> activeElevation(UUID crateId) {
    AppUser user = currentUser();
    if (!"ADMIN".equals(user.getRole())) return Optional.empty();
    return elevations.findByAdminUserIdAndCrateIdAndEndedAtIsNullAndExpiresAtAfter(
        user.getId(), crateId, Instant.now()).stream().findFirst();
  }

  private static Authentication authentication() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !auth.isAuthenticated()) throw new AccessDeniedException("Authentication required");
    return auth;
  }
}
