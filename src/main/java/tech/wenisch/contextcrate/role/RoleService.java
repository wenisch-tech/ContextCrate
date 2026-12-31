package tech.wenisch.contextcrate.role;

import java.util.*;
import java.util.stream.Collectors;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wenisch.contextcrate.domain.AuditLog;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.repository.AppUserRepository;
import tech.wenisch.contextcrate.repository.AuditLogRepository;
import tech.wenisch.contextcrate.repository.CrateRepository;
import tech.wenisch.contextcrate.repository.SharedModelRepository;
import tech.wenisch.contextcrate.service.CrateAccessService;

/** Administration of roles, their users and the user responsible for a crate. */
@Service
public class RoleService {
  public record UserRole(AccessRole role, boolean manual, boolean oidc) {}

  private final RoleStore store;
  private final PermissionService permissions;
  private final CrateAccessService access;
  private final AppUserRepository users;
  private final CrateRepository crates;
  private final SharedModelRepository models;
  private final AuditLogRepository audits;

  public RoleService(RoleStore store, PermissionService permissions, CrateAccessService access, AppUserRepository users,
      CrateRepository crates, SharedModelRepository models, AuditLogRepository audits) {
    this.store = store; this.permissions = permissions; this.access = access; this.users = users;
    this.crates = crates; this.models = models; this.audits = audits;
  }

  public List<AccessRole> roles() { requireAdmin(); return List.copyOf(store.all().values()); }

  public AccessRole role(UUID id) {
    requireAdmin();
    var role = store.all().get(id);
    if (role == null) throw new NoSuchElementException("Unknown role");
    return role;
  }

  /** How many users each role is assigned to; the Default role counts everyone without another role, except administrators. */
  public Map<UUID, Long> userCounts() {
    requireAdmin();
    var assignments = store.assignments();
    var counts = new HashMap<UUID, Long>(assignments.stream().collect(Collectors.groupingBy(RoleStore.Assignment::roleId,
        Collectors.mapping(RoleStore.Assignment::userId, Collectors.collectingAndThen(Collectors.toSet(), s -> (long) s.size())))));
    var assigned = assignments.stream().map(RoleStore.Assignment::userId).collect(Collectors.toSet());
    counts.put(AccessRole.DEFAULT_ID, users.findAll().stream().filter(u -> !"ADMIN".equals(u.getRole()) && !assigned.contains(u.getId())).count());
    return counts;
  }

  /** The assigned roles of every user that has one. */
  public Map<UUID, List<UserRole>> userRoles() {
    requireAdmin();
    var all = store.all();
    var origins = new HashMap<UUID, Map<UUID, Set<RoleStore.Origin>>>();
    for (var a : store.assignments())
      origins.computeIfAbsent(a.userId(), k -> new HashMap<>()).computeIfAbsent(a.roleId(), k -> EnumSet.noneOf(RoleStore.Origin.class)).add(a.origin());
    var result = new HashMap<UUID, List<UserRole>>();
    origins.forEach((user, roles) -> result.put(user, roles.entrySet().stream().filter(e -> all.containsKey(e.getKey()))
        .map(e -> new UserRole(all.get(e.getKey()), e.getValue().contains(RoleStore.Origin.MANUAL), e.getValue().contains(RoleStore.Origin.OIDC)))
        .sorted(Comparator.comparing(r -> r.role().name(), String.CASE_INSENSITIVE_ORDER)).toList()));
    return result;
  }

  @Transactional
  public AccessRole create(AccessRole draft) {
    requireAdmin();
    var role = validated(draft.with(UUID.randomUUID(), cleanName(draft.name()), false), null);
    store.insert(role);
    audit("ROLE_CREATED", role);
    return role;
  }

  @Transactional
  public AccessRole update(UUID id, AccessRole draft) {
    requireAdmin();
    var current = role(id);
    // The Default role keeps its name, and cannot be mapped: it applies to users without a role.
    if (current.builtIn() && !draft.oidcValues().isEmpty())
      throw new IllegalArgumentException("The Default role applies to users without another role and cannot be mapped");
    var role = validated(draft.with(id, current.builtIn() ? current.name() : cleanName(draft.name()), current.builtIn()), current);
    store.write(role);
    audit("ROLE_UPDATED", role);
    return role;
  }

  /** A copy with the same permissions and limits, without users, identity provider values and crate access. */
  @Transactional
  public AccessRole duplicate(UUID id) {
    var source = role(id);
    String name = source.name() + " (copy)";
    for (int i = 2; nameTaken(name, null); i++) name = source.name() + " (copy " + i + ")";
    return create(new AccessRole(null, name, source.description(), false, source.permissions(), source.limits(), source.modelAccess(),
        source.models(), source.allConnectors(), source.connectors(), Map.of(), List.of()));
  }

  /** Users left without a role fall back to the Default role. */
  @Transactional
  public void delete(UUID id) {
    var role = role(id);
    if (role.builtIn()) throw new IllegalStateException("The Default role cannot be deleted");
    store.delete(id);
    audit("ROLE_DELETED", role);
  }

  /** Sets the roles an administrator assigned to a user; those from the identity provider stay as they are. */
  @Transactional
  public void assign(UUID userId, Collection<UUID> roleIds) {
    requireAdmin();
    var user = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Unknown user"));
    var all = store.all();
    for (UUID id : roleIds) {
      if (!all.containsKey(id)) throw new IllegalArgumentException("Unknown role");
      if (all.get(id).builtIn()) throw new IllegalArgumentException("The Default role applies automatically to users without another role");
    }
    store.assign(userId, RoleStore.Origin.MANUAL, roleIds);
    audits.save(new AuditLog(actor(), "USER_ROLES_CHANGED", user.getEmail(),
        roleIds.stream().map(id -> all.get(id).name()).sorted().collect(Collectors.joining(", "))));
  }

  /** Replaces the roles a user has from the identity provider with those mapped to the given role and group names. */
  @Transactional
  public void synchronize(UUID userId, Collection<String> claimValues) {
    var held = claimValues.stream().map(RoleService::normalizeClaim).collect(Collectors.toSet());
    var matching = store.all().values().stream().filter(r -> !r.builtIn() && r.oidcValues().stream().map(RoleService::normalizeClaim).anyMatch(held::contains))
        .map(AccessRole::id).toList();
    store.assign(userId, RoleStore.Origin.OIDC, matching);
  }

  /** Letter case and the leading slash of a Keycloak group path do not matter. */
  static String normalizeClaim(String value) {
    String text = value.strip().toLowerCase(Locale.ROOT);
    return text.startsWith("/") ? text.substring(1) : text;
  }

  /** @return what the crate exceeds under its new user's role; it keeps working, but cannot grow */
  @Transactional
  public List<String> responsible(UUID crateId, UUID userId) {
    requireAdmin();
    Crate crate = crates.findById(crateId).orElseThrow();
    var user = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Unknown user"));
    crate.responsibleUser(userId);
    crates.saveAndFlush(crate);
    audits.save(new AuditLog(crateId, actor(), "CRATE_RESPONSIBLE_CHANGED", crateId.toString(), user.getEmail()));
    var allowed = permissions.forUser(user);
    var warnings = new ArrayList<String>();
    long count = permissions.crates(userId), bytes = permissions.storage(userId);
    if (allowed.limit(Limit.CRATES) > 0 && count > allowed.limit(Limit.CRATES))
      warnings.add(user.getEmail() + " is now responsible for " + count + " crates; the role allows " + allowed.limit(Limit.CRATES));
    if (allowed.limit(Limit.STORAGE_BYTES) > 0 && bytes > allowed.limit(Limit.STORAGE_BYTES))
      warnings.add(user.getEmail() + " now stores " + StorageSize.readable(bytes) + "; the role allows " + StorageSize.readable(allowed.limit(Limit.STORAGE_BYTES)));
    return warnings;
  }

  private AccessRole validated(AccessRole role, AccessRole previous) {
    if (nameTaken(role.name(), role.id())) throw new IllegalArgumentException("A role named \"" + role.name() + "\" already exists");
    if (role.description() != null && role.description().length() > 1000) throw new IllegalArgumentException("The description is too long");
    role.limits().forEach((limit, value) -> { if (value < 0) throw new IllegalArgumentException(limit.label() + " must be 0 (unlimited) or more"); });
    if (role.connectors().stream().anyMatch(c -> c.internal())) throw new IllegalArgumentException("Unknown source type");
    if (models.findAllById(role.models()).size() != role.models().size()) throw new IllegalArgumentException("Unknown shared model");
    var values = new LinkedHashMap<String, String>();
    for (String value : role.oidcValues()) {
      if (value.isBlank()) continue;
      if (value.strip().length() > 300) throw new IllegalArgumentException("An identity provider role is too long");
      values.putIfAbsent(normalizeClaim(value), value.strip());
    }
    for (var grant : role.crates().entrySet()) {
      if (grant.getValue() == CrateMember.Role.OWNER) throw new IllegalArgumentException("A role can give Viewer or Editor access to a crate");
      var before = previous == null ? null : previous.crates().get(grant.getKey());
      if (grant.getValue() == before) continue;
      // Otherwise a role would be a way around the audited elevation.
      try {
        access.require(grant.getKey(), CrateMember.Role.OWNER);
      } catch (AccessDeniedException e) {
        throw LimitExceededException.notAllowed("To give a role access to a crate you have to own the crate or start an elevation for it first");
      }
      audits.save(new AuditLog(grant.getKey(), actor(), "ROLE_ACCESS_GRANTED", role.name(), grant.getValue().name()));
    }
    if (previous != null)
      for (UUID removed : previous.crates().keySet())
        if (!role.crates().containsKey(removed)) audits.save(new AuditLog(removed, actor(), "ROLE_ACCESS_REVOKED", role.name(), ""));
    return new AccessRole(role.id(), role.name(), role.description() == null || role.description().isBlank() ? null : role.description().strip(), role.builtIn(),
        role.permissions(), role.limits(), role.modelAccess(), role.modelAccess() == AccessRole.ModelAccess.SELECTED ? role.models() : Set.of(),
        role.allConnectors(), role.allConnectors() ? Set.of() : role.connectors(), role.crates(), List.copyOf(values.values()));
  }

  private boolean nameTaken(String name, UUID except) {
    return store.all().values().stream().anyMatch(r -> r.name().equalsIgnoreCase(name) && !r.id().equals(except));
  }

  private static String cleanName(String name) {
    if (name == null || name.isBlank() || name.strip().length() > 120) throw new IllegalArgumentException("A role name with at most 120 characters is required");
    return name.strip();
  }

  private void audit(String action, AccessRole role) { audits.save(new AuditLog(actor(), action, role.id().toString(), role.name())); }
  private String actor() { return access.currentUser().getEmail(); }
  private void requireAdmin() { if (!access.isAdmin()) throw new AccessDeniedException("Administrator required"); }
}
