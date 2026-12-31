package tech.wenisch.contextcrate.role;

import java.util.*;
import tech.wenisch.contextcrate.domain.ConnectorType;
import tech.wenisch.contextcrate.domain.CrateMember;

/** What a user may do once all of their roles are combined. The most generous role wins for every single setting. */
public record EffectivePermissions(boolean unrestricted, Set<Permission> permissions, Map<Limit, Long> limits,
    AccessRole.ModelAccess modelAccess, Set<UUID> models, boolean allConnectors, Set<ConnectorType> connectors,
    Map<UUID, CrateMember.Role> crates, List<String> roles) {

  /** Administrators, and crates nobody is responsible for. */
  public static final EffectivePermissions UNRESTRICTED = new EffectivePermissions(true, EnumSet.allOf(Permission.class),
      Map.of(), AccessRole.ModelAccess.ALL, Set.of(), true, Set.of(), Map.of(), List.of());

  public static EffectivePermissions merge(Collection<AccessRole> roles) {
    if (roles.isEmpty()) throw new IllegalArgumentException("At least one role is required");
    var permissions = EnumSet.noneOf(Permission.class);
    var models = new HashSet<UUID>();
    var connectors = new HashSet<ConnectorType>();
    var crates = new HashMap<UUID, CrateMember.Role>();
    var modelAccess = AccessRole.ModelAccess.NONE;
    boolean allConnectors = false;
    for (AccessRole role : roles) {
      permissions.addAll(role.permissions());
      if (role.modelAccess().compareTo(modelAccess) > 0) modelAccess = role.modelAccess();
      if (role.modelAccess() == AccessRole.ModelAccess.SELECTED) models.addAll(role.models());
      allConnectors |= role.allConnectors();
      connectors.addAll(role.connectors());
      role.crates().forEach((crate, access) -> crates.merge(crate, access, (a, b) -> a.includes(b) ? a : b));
    }
    var limits = new EnumMap<Limit, Long>(Limit.class);
    for (Limit limit : Limit.values()) {
      // A role that forbids something must not lift another role's limit on it with its own, meaningless 0.
      var relevant = roles.stream().filter(r -> limit.requires() == null || r.allows(limit.requires())).toList();
      limits.put(limit, (relevant.isEmpty() ? roles : relevant).stream().map(r -> r.limit(limit))
          .reduce(limit::mostGenerous).orElse(0L));
    }
    return new EffectivePermissions(false, Collections.unmodifiableSet(permissions), Collections.unmodifiableMap(limits),
        modelAccess, Set.copyOf(models), allConnectors, Set.copyOf(connectors), Map.copyOf(crates),
        roles.stream().map(AccessRole::name).sorted(String.CASE_INSENSITIVE_ORDER).toList());
  }

  public boolean allows(Permission permission) { return unrestricted || permissions.contains(permission); }

  /** 0 means unlimited. */
  public long limit(Limit limit) { return unrestricted ? 0 : limits.getOrDefault(limit, 0L); }

  public boolean allowsModel(UUID modelId) {
    return unrestricted || modelAccess == AccessRole.ModelAccess.ALL
        || modelAccess == AccessRole.ModelAccess.SELECTED && models.contains(modelId);
  }

  public boolean allowsConnector(ConnectorType type) { return unrestricted || allConnectors || type.internal() || connectors.contains(type); }

  public void require(Permission permission) {
    if (!allows(permission)) throw LimitExceededException.notAllowed("Not allowed by your role: " + permission.label());
  }

  /** @param current how many exist already; one more must still fit */
  public void requireRoom(Limit limit, long current) { requireRoom(limit, current, 1); }

  public void requireRoom(Limit limit, long current, long additional) {
    long maximum = limit(limit);
    if (maximum > 0 && current + additional > maximum)
      throw LimitExceededException.quota(limit.label() + ": the limit of " + maximum + " is reached");
  }
}
