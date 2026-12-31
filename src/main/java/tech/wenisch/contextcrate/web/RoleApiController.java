package tech.wenisch.contextcrate.web;

import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.role.AccessRole;
import tech.wenisch.contextcrate.role.AccountLimits;
import tech.wenisch.contextcrate.role.RoleService;
import tech.wenisch.contextcrate.service.CrateAccessService;

/** Roles, their users, and the user responsible for a crate. Everything below {@code /admin} needs an administrator. */
@RestController
@RequestMapping("/api/v1")
public class RoleApiController {
  private final RoleService roles;
  private final AccountLimits limits;
  private final CrateAccessService access;

  public RoleApiController(RoleService roles, AccountLimits limits, CrateAccessService access) {
    this.roles = roles; this.limits = limits; this.access = access;
  }

  @GetMapping("/admin/roles") public List<AccessRole> list() { return roles.roles(); }
  @GetMapping("/admin/roles/{id}") public AccessRole role(@PathVariable UUID id) { return roles.role(id); }
  @PostMapping("/admin/roles") @ResponseStatus(HttpStatus.CREATED) public AccessRole create(@RequestBody AccessRole role) { return roles.create(role); }
  @PutMapping("/admin/roles/{id}") public AccessRole update(@PathVariable UUID id, @RequestBody AccessRole role) { return roles.update(id, role); }
  @PostMapping("/admin/roles/{id}/duplicate") @ResponseStatus(HttpStatus.CREATED) public AccessRole duplicate(@PathVariable UUID id) { return roles.duplicate(id); }
  @DeleteMapping("/admin/roles/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) public void delete(@PathVariable UUID id) { roles.delete(id); }

  @GetMapping("/admin/users/{id}/roles")
  public List<UserRoleResponse> userRoles(@PathVariable UUID id) {
    return roles.userRoles().getOrDefault(id, List.of()).stream()
        .map(r -> new UserRoleResponse(r.role().id(), r.role().name(), r.manual(), r.oidc())).toList();
  }

  /** Replaces the roles assigned by administrators; those from the identity provider stay. */
  @PutMapping("/admin/users/{id}/roles")
  public List<UserRoleResponse> assign(@PathVariable UUID id, @RequestBody RoleAssignment request) {
    if (request.roleIds() == null) throw new IllegalArgumentException("roleIds is required");
    roles.assign(id, request.roleIds());
    return userRoles(id);
  }

  @PutMapping("/admin/crates/{id}/responsible-user")
  public ResponsibleResponse responsible(@PathVariable UUID id, @RequestBody ResponsibleRequest request) {
    if (request.userId() == null) throw new IllegalArgumentException("userId is required");
    return new ResponsibleResponse(id, request.userId(), roles.responsible(id, request.userId()));
  }

  @GetMapping("/account/limits") public AccountLimits.View limits() { return limits.of(access.currentUser()); }

  public record UserRoleResponse(UUID id, String name, boolean manual, boolean oidc) {}
  public record RoleAssignment(List<UUID> roleIds) {}
  public record ResponsibleRequest(UUID userId) {}
  public record ResponsibleResponse(UUID crateId, UUID userId, List<String> warnings) {}
}
