package tech.wenisch.contextcrate.web;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import tech.wenisch.contextcrate.repository.AppUserRepository;
import tech.wenisch.contextcrate.service.ApiKeyService;
import tech.wenisch.contextcrate.service.CrateAccessService;

@Controller
public class AccountController {
  private final CrateAccessService access;private final AppUserRepository users;
  private final PasswordEncoder passwords;
  private final ApiKeyService apiKeys;
  public AccountController(CrateAccessService access,AppUserRepository users,PasswordEncoder passwords,
      ApiKeyService apiKeys){
    this.access=access;this.users=users;this.passwords=passwords;this.apiKeys=apiKeys;
  }
  @GetMapping("/change-password") String form(){return "change-password";}
  @PostMapping("/change-password") String change(@RequestParam String currentPassword,
      @RequestParam String newPassword,@RequestParam String confirmation){
    var user=access.currentUser();
    if(!passwords.matches(currentPassword,user.getPasswordHash()))
      throw new IllegalArgumentException("Current password is incorrect");
    if(newPassword.length()<12)throw new IllegalArgumentException("New password must contain at least 12 characters");
    if(!newPassword.equals(confirmation))throw new IllegalArgumentException("Password confirmation does not match");
    user.changePassword(passwords.encode(newPassword));users.save(user);return "redirect:/";
  }

  private tech.wenisch.contextcrate.role.PermissionService permissions;
  private tech.wenisch.contextcrate.role.AccountLimits limits;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setRoles(tech.wenisch.contextcrate.role.PermissionService permissions, tech.wenisch.contextcrate.role.AccountLimits limits) { this.permissions = permissions; this.limits = limits; }

  @GetMapping("/account/limits")
  String limits(Model model) {
    model.addAttribute("isAdmin", access.isAdmin());
    model.addAttribute("currentUser", access.currentUser());
    model.addAttribute("limits", limits.of(access.currentUser()));
    return "account-limits";
  }

  @GetMapping("/account/api-keys")
  String apiKeys(Model model) {
    model.addAttribute("isAdmin", access.isAdmin());
    model.addAttribute("currentUser", access.currentUser());
    model.addAttribute("keysAllowed", permissions == null || permissions.forUser(access.currentUser()).allows(tech.wenisch.contextcrate.role.Permission.PERSONAL_API_KEYS));
    model.addAttribute("keys", apiKeys.personalKeys(access.currentUser().getId()));
    return "account-api-keys";
  }

  @PostMapping("/account/api-keys")
  String createApiKey(@RequestParam String name, RedirectAttributes redirect) {
    try {
      redirect.addFlashAttribute("createdToken", apiKeys.createPersonal(access.currentUser().getId(), name));
    } catch (IllegalArgumentException | tech.wenisch.contextcrate.role.LimitExceededException e) {
      redirect.addFlashAttribute("keyError", e.getMessage());
    }
    return "redirect:/account/api-keys";
  }

  @PostMapping("/account/api-keys/{id}/revoke")
  String revokeApiKey(@PathVariable java.util.UUID id) {
    apiKeys.revokePersonal(access.currentUser().getId(), id);
    return "redirect:/account/api-keys";
  }
}
