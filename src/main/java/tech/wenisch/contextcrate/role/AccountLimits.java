package tech.wenisch.contextcrate.role;

import java.util.*;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.domain.AppUser;

/** Everything a user's roles allow, what is used of it, and which role each part comes from. */
@Service
public class AccountLimits {
  /** @param grantedBy names of the roles that allow it */
  public record Allowed(Permission permission, String label, String group, boolean allowed, List<String> grantedBy) {}

  /** @param value 0 is unlimited; @param used null where nothing is counted per user; @param setBy names of the roles the value comes from */
  public record Capped(Limit limit, String label, long value, Long used, String valueText, String usedText, List<String> setBy) {}

  public record View(boolean unrestricted, List<String> roles, List<Capped> limits, List<Allowed> permissions,
      AccessRole.ModelAccess sharedModels, boolean allSourceTypes, List<String> sourceTypes) {}

  private final PermissionService permissions;
  private final UsageGuard usage;

  public AccountLimits(PermissionService permissions, UsageGuard usage) { this.permissions = permissions; this.usage = usage; }

  public View of(AppUser user) {
    var effective = permissions.forUser(user);
    var roles = effective.unrestricted() ? List.<AccessRole>of() : permissions.rolesOf(user.getId());
    var limits = new ArrayList<Capped>();
    for (Limit limit : Limit.values()) {
      long value = effective.limit(limit);
      Long used = switch (limit) {
        case CRATES -> permissions.crates(user.getId());
        case STORAGE_BYTES -> permissions.storage(user.getId());
        case ANSWERS_PER_DAY -> value == 0 ? null : (Long) usage.answersToday(user.getId());
        default -> null;
      };
      boolean available = limit.requires() == null || effective.allows(limit.requires());
      limits.add(new Capped(limit, limit.label(), value, used, available ? text(limit, value) : "Not allowed", used == null ? null : amount(limit, used),
          roles.stream().filter(r -> limit.requires() == null || r.allows(limit.requires())).filter(r -> r.limit(limit) == value).map(AccessRole::name).toList()));
    }
    var allowed = Arrays.stream(Permission.values()).map(p -> new Allowed(p, p.label(), p.group().name(), effective.allows(p),
        roles.stream().filter(r -> r.allows(p)).map(AccessRole::name).toList())).toList();
    return new View(effective.unrestricted(), effective.roles(), limits, allowed,
        effective.modelAccess(), effective.allConnectors(), effective.connectors().stream().map(Enum::name).sorted().toList());
  }

  private static String text(Limit limit, long value) {
    if (value == 0) return limit == Limit.SCHEDULE_MINUTES ? "No minimum" : "Unlimited";
    return amount(limit, value);
  }

  private static String amount(Limit limit, long value) {
    return limit == Limit.STORAGE_BYTES ? StorageSize.readable(value) : String.valueOf(value);
  }
}
