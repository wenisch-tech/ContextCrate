package tech.wenisch.contextcrate.role;

import java.util.*;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.domain.AppUser;
import tech.wenisch.contextcrate.domain.CrateMember;

/** Answers what a user may do, and what the user responsible for a crate may do with it. */
@Service
public class PermissionService {
  private final RoleStore store;

  public PermissionService(RoleStore store) { this.store = store; }

  public EffectivePermissions forUser(AppUser user) { return "ADMIN".equals(user.getRole()) ? EffectivePermissions.UNRESTRICTED : ofRoles(user.getId()); }

  public EffectivePermissions forUser(UUID userId) {
    return store.admin(userId).orElse(false) ? EffectivePermissions.UNRESTRICTED : ofRoles(userId);
  }

  /** The permissions that apply to a crate: those of the user responsible for it. */
  public EffectivePermissions forCrate(UUID crateId) {
    var responsible = store.responsible(crateId);
    return responsible.userId() == null || responsible.admin() ? EffectivePermissions.UNRESTRICTED : ofRoles(responsible.userId());
  }

  /** The user responsible for a crate, or null. */
  public UUID responsibleUser(UUID crateId) { return store.responsible(crateId).userId(); }

  private EffectivePermissions ofRoles(UUID userId) {
    return EffectivePermissions.merge(rolesOf(userId));
  }

  /** The roles that apply to a user: the assigned ones, or the Default role without any. */
  public List<AccessRole> rolesOf(UUID userId) {
    var all = store.all();
    var assigned = store.roleIds(userId).stream().map(all::get).filter(Objects::nonNull)
        .sorted(Comparator.comparing(AccessRole::name, String.CASE_INSENSITIVE_ORDER)).toList();
    return assigned.isEmpty() ? List.of(all.get(AccessRole.DEFAULT_ID)) : assigned;
  }

  /** Crates a user reaches through a role. None for administrators, who could assign themselves and so avoid the audited elevation. */
  public Map<UUID, CrateMember.Role> roleCrates(AppUser user) { return forUser(user).crates(); }

  public long crates(UUID userId) { return store.cratesOf(userId); }
  public long storage(UUID userId) { return store.storageOf(userId); }

  /** Call inside the transaction that creates the crate. */
  public void requireRoomForCrate(AppUser user) {
    var permissions = forUser(user);
    if (permissions.limit(Limit.CRATES) == 0) return;
    store.lockUser(user.getId());
    permissions.requireRoom(Limit.CRATES, store.cratesOf(user.getId()));
  }

  public record RoleAccess(String role, CrateMember.Role access) {}

  /** The roles whose users reach a crate without being its members. */
  public List<RoleAccess> roleAccess(UUID crateId) {
    return store.all().values().stream().filter(r -> r.crates().containsKey(crateId))
        .map(r -> new RoleAccess(r.name(), r.crates().get(crateId))).sorted(Comparator.comparing(RoleAccess::role, String.CASE_INSENSITIVE_ORDER)).toList();
  }

  /** Call inside the transaction that adds the member. */
  public void lockCrate(UUID crateId) { store.lockCrate(crateId); }

  /** Refuses work that would add files to a storage that is already full. */
  public void requireStorage(UUID crateId) {
    if (remainingStorage(crateId) <= 0 && !store.ownStorage(crateId)) throw storageFull(crateId);
  }

  /** Refuses to add this many bytes to the built-in storage in a crate the user is about to create. */
  public void requireStorage(AppUser user, long additional) {
    long limit = forUser(user).limit(Limit.STORAGE_BYTES);
    if (limit > 0 && additional > 0 && store.storageOf(user.getId()) + additional > limit) throw storageFull(limit);
  }

  /** Bytes the responsible user may still store in the built-in storage, {@link Long#MAX_VALUE} without a limit; 0 or less when it is full. */
  public long remainingStorage(UUID crateId) {
    var responsible = store.responsible(crateId);
    if (responsible.userId() == null || responsible.admin()) return Long.MAX_VALUE;
    long limit = ofRoles(responsible.userId()).limit(Limit.STORAGE_BYTES);
    return limit == 0 ? Long.MAX_VALUE : limit - store.storageOf(responsible.userId());
  }

  public LimitExceededException storageFull(UUID crateId) { return storageFull(forCrate(crateId).limit(Limit.STORAGE_BYTES)); }

  private static LimitExceededException storageFull(long limit) {
    return LimitExceededException.quota("The storage limit of " + StorageSize.readable(limit) + " is reached. Delete sources or crates, or ask an administrator to raise it.");
  }
}
