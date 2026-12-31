package tech.wenisch.contextcrate.role;

import java.util.*;
import tech.wenisch.contextcrate.domain.ConnectorType;
import tech.wenisch.contextcrate.domain.CrateMember;

/** A role as configured by an administrator. Immutable; {@link RoleStore} reads and writes it. */
public record AccessRole(UUID id, String name, String description, boolean builtIn, Set<Permission> permissions,
    Map<Limit, Long> limits, ModelAccess modelAccess, Set<UUID> models, boolean allConnectors,
    Set<ConnectorType> connectors, Map<UUID, CrateMember.Role> crates, List<String> oidcValues) {
  /** The built-in role of every user without another role. */
  public static final UUID DEFAULT_ID = UUID.fromString("00000000-0000-0000-0000-0000000000d0");

  /** Which of the administrator's shared models may be selected. */
  public enum ModelAccess { NONE, SELECTED, ALL }

  public AccessRole {
    permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
    var values = new EnumMap<Limit, Long>(Limit.class);
    for (Limit limit : Limit.values()) {
      Long value = limits == null ? null : limits.get(limit);
      values.put(limit, value == null ? 0L : value);
    }
    limits = Collections.unmodifiableMap(values);
    modelAccess = modelAccess == null ? ModelAccess.ALL : modelAccess;
    models = models == null ? Set.of() : Set.copyOf(models);
    connectors = connectors == null ? Set.of() : Set.copyOf(connectors);
    crates = crates == null ? Map.of() : Map.copyOf(crates);
    oidcValues = oidcValues == null ? List.of() : List.copyOf(oidcValues);
  }

  public boolean allows(Permission permission) { return permissions.contains(permission); }
  public long limit(Limit limit) { return limits.get(limit); }
  /** The storage limit as the GUI shows it. */
  public String storageGigabytes() { return StorageSize.gigabytes(limit(Limit.STORAGE_BYTES)); }

  AccessRole with(UUID id, String name, boolean builtIn) {
    return new AccessRole(id, name, description, builtIn, permissions, limits, modelAccess, models, allConnectors, connectors, crates, oidcValues);
  }
}
