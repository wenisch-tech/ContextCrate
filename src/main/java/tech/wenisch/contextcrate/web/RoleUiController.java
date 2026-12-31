package tech.wenisch.contextcrate.web;

import java.util.*;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import tech.wenisch.contextcrate.domain.ConnectorType;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.domain.SharedModel;
import tech.wenisch.contextcrate.repository.AppUserRepository;
import tech.wenisch.contextcrate.repository.CrateRepository;
import tech.wenisch.contextcrate.role.*;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.SharedModelService;
import tech.wenisch.contextcrate.service.UserAdministrationService;

/** The role editor and the roles of one user, both part of the administration. */
@Controller
@RequestMapping("/admin")
public class RoleUiController {
  private final RoleService roles;
  private final AccountLimits limits;
  private final UserAdministrationService administration;
  private final CrateAccessService access;
  private final SharedModelService models;
  private final CrateRepository crates;
  private final AppUserRepository users;

  public RoleUiController(RoleService roles, AccountLimits limits, UserAdministrationService administration, CrateAccessService access,
      SharedModelService models, CrateRepository crates, AppUserRepository users) {
    this.roles = roles; this.limits = limits; this.administration = administration; this.access = access;
    this.models = models; this.crates = crates; this.users = users;
  }

  @ModelAttribute
  void admin(Model model) {
    administration.requireAdmin();
    model.addAttribute("isAdmin", true);
    model.addAttribute("currentUser", access.currentUser());
  }

  @GetMapping("/roles/new")
  String create(Model model) {
    // Starts like the Default role, so that only the differences have to be entered.
    var base = roles.role(AccessRole.DEFAULT_ID);
    return form(model, new AccessRole(null, "", "", false, base.permissions(), base.limits(), base.modelAccess(), base.models(),
        base.allConnectors(), base.connectors(), Map.of(), List.of()), null);
  }

  @GetMapping("/roles/{id}")
  String edit(@PathVariable UUID id, Model model) { return form(model, roles.role(id), null); }

  @PostMapping("/roles")
  String create(@RequestParam MultiValueMap<String, String> input, Model model) { return save(null, input, model); }

  @PostMapping("/roles/{id}")
  String update(@PathVariable UUID id, @RequestParam MultiValueMap<String, String> input, Model model) { return save(id, input, model); }

  /** A refused form is shown again as it was entered. */
  private String save(UUID id, MultiValueMap<String, String> input, Model model) {
    var problems = new ArrayList<String>();
    var draft = read(id, input, problems);
    if (problems.isEmpty()) try {
      if (id == null) roles.create(draft); else roles.update(id, draft);
      return "redirect:/admin?roleSaved#roles";
    } catch (IllegalArgumentException | IllegalStateException e) {
      problems.add(e.getMessage());
    }
    return form(model, draft, String.join(". ", problems));
  }

  @PostMapping("/roles/{id}/duplicate")
  String duplicate(@PathVariable UUID id) { return "redirect:/admin/roles/" + roles.duplicate(id).id(); }

  @PostMapping("/roles/{id}/delete")
  String delete(@PathVariable UUID id) {
    roles.delete(id);
    return "redirect:/admin?roleDeleted#roles";
  }

  private String form(Model model, AccessRole role, String error) {
    model.addAttribute("role", role);
    model.addAttribute("error", error);
    model.addAttribute("userCount", role.id() == null ? 0L : roles.userCounts().getOrDefault(role.id(), 0L));
    model.addAttribute("oidcText", String.join("\n", role.oidcValues()));
    model.addAttribute("permissionGroups", permissionGroups());
    model.addAttribute("contentLimits", List.of(Limit.SOURCES, Limit.DOCUMENTS, Limit.SCHEDULE_MINUTES));
    model.addAttribute("usageLimits", List.of(Limit.PARALLEL_INDEXING, Limit.PARALLEL_ANSWERS, Limit.REQUESTS_PER_MINUTE, Limit.ANSWERS_PER_DAY));
    model.addAttribute("sharedModels", models.all().stream().sorted(Comparator.comparing((SharedModel m) -> m.getKind()).thenComparing(SharedModel::getName)).toList());
    model.addAttribute("connectorTypes", Arrays.stream(ConnectorType.values()).filter(t -> !t.internal()).toList());
    model.addAttribute("allCrates", crates.findAll().stream().sorted(Comparator.comparing(c -> c.getName().toLowerCase(Locale.ROOT))).toList());
    return "admin-role";
  }

  private static Map<String, List<Permission>> permissionGroups() {
    var groups = new LinkedHashMap<String, List<Permission>>();
    for (Permission permission : Permission.values()) groups.computeIfAbsent(permission.group().name(), k -> new ArrayList<>()).add(permission);
    return groups;
  }

  private AccessRole read(UUID id, MultiValueMap<String, String> input, List<String> problems) {
    var limits = new EnumMap<Limit, Long>(Limit.class);
    for (Limit limit : Limit.values()) {
      String text = input.getFirst("limit_" + limit.name());
      try {
        limits.put(limit, limit == Limit.STORAGE_BYTES ? StorageSize.bytes(text) : text == null || text.isBlank() ? 0 : Long.parseLong(text.strip()));
      } catch (NumberFormatException e) {
        problems.add(limit.label() + " must be a whole number, 0 for unlimited");
      } catch (IllegalArgumentException e) {
        problems.add(e.getMessage());
      }
    }
    var granted = new HashMap<UUID, CrateMember.Role>();
    input.forEach((name, values) -> {
      if (name.startsWith("crate_") && !values.getFirst().isBlank())
        granted.put(UUID.fromString(name.substring("crate_".length())), CrateMember.Role.valueOf(values.getFirst()));
    });
    String oidc = input.getFirst("oidcValues");
    var permissions = EnumSet.noneOf(Permission.class);
    for (String name : input.getOrDefault("permissions", List.of())) permissions.add(Permission.valueOf(name));
    var current = id == null ? null : roles.role(id);
    String name = input.getFirst("name");
    return new AccessRole(id, current != null && current.builtIn() ? current.name() : name == null ? "" : name, input.getFirst("description"),
        current != null && current.builtIn(), permissions, limits,
        AccessRole.ModelAccess.valueOf(Objects.requireNonNullElse(input.getFirst("modelAccess"), "NONE")),
        new HashSet<>(input.getOrDefault("models", List.of()).stream().map(UUID::fromString).toList()),
        !"SELECTED".equals(input.getFirst("connectorAccess")),
        new HashSet<>(input.getOrDefault("connectors", List.of()).stream().map(ConnectorType::valueOf).toList()),
        granted, oidc == null ? List.of() : oidc.lines().map(String::strip).filter(v -> !v.isEmpty()).toList());
  }

  @GetMapping("/users/{id}/access")
  String user(@PathVariable UUID id, Model model) {
    var user = users.findById(id).orElseThrow();
    var held = roles.userRoles().getOrDefault(id, List.of());
    model.addAttribute("user", user);
    model.addAttribute("roles", roles.roles().stream().filter(r -> !r.builtIn()).toList());
    model.addAttribute("manualRoles", held.stream().filter(RoleService.UserRole::manual).map(r -> r.role().id()).toList());
    model.addAttribute("oidcRoles", held.stream().filter(RoleService.UserRole::oidc).map(r -> r.role().id()).toList());
    model.addAttribute("limits", limits.of(user));
    return "admin-user";
  }

  @PostMapping("/users/{id}/access")
  String assign(@PathVariable UUID id, @RequestParam(required = false) List<UUID> roleIds) {
    roles.assign(id, roleIds == null ? List.of() : roleIds);
    return "redirect:/admin/users/" + id + "/access?saved";
  }

  @PostMapping("/crates/{id}/responsible-user")
  String responsible(@PathVariable UUID id, @RequestParam UUID userId, RedirectAttributes redirect) {
    var warnings = roles.responsible(id, userId);
    if (!warnings.isEmpty()) redirect.addFlashAttribute("responsibleWarning", String.join(". ", warnings) + ". Existing content keeps working, but nothing can be added.");
    return "redirect:/admin?responsibleSaved#crates";
  }
}
