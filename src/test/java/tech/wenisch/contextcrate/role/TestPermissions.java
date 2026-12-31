package tech.wenisch.contextcrate.role;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.lenient;

import java.util.*;
import tech.wenisch.contextcrate.domain.AppUser;

/** Roles for tests that build their services by hand. */
public final class TestPermissions {
  private TestPermissions() {}

  public static AccessRole role(String name, Set<Permission> permissions, Map<Limit, Long> limits) {
    return new AccessRole(UUID.randomUUID(), name, null, false, permissions, limits, AccessRole.ModelAccess.ALL, Set.of(), true, Set.of(), Map.of(), List.of());
  }

  public static EffectivePermissions allowing(Permission... permissions) {
    return EffectivePermissions.merge(List.of(role("Test", Set.of(permissions), Map.of())));
  }

  public static EffectivePermissions without(Permission... forbidden) {
    var permissions = EnumSet.allOf(Permission.class);
    permissions.removeAll(List.of(forbidden));
    return EffectivePermissions.merge(List.of(role("Test", permissions, Map.of())));
  }

  /** The same permissions for every user and every crate. */
  public static PermissionService service(EffectivePermissions permissions) {
    var service = mock(PermissionService.class);
    set(service, permissions);
    return service;
  }

  public static void set(PermissionService service, EffectivePermissions permissions) {
    lenient().when(service.forUser(any(AppUser.class))).thenReturn(permissions);
    lenient().when(service.forUser(any(UUID.class))).thenReturn(permissions);
    lenient().when(service.forCrate(any())).thenReturn(permissions);
  }
}
