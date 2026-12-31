package tech.wenisch.contextcrate.role;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tech.wenisch.contextcrate.domain.ConnectorType;
import tech.wenisch.contextcrate.domain.CrateMember;

/** Reads and writes roles and their assignments. The columns of the role table follow {@link Permission} and {@link Limit}. */
@Repository
public class RoleStore {
  public enum Origin { MANUAL, OIDC }
  public record Assignment(UUID userId, UUID roleId, Origin origin) {}
  /** The user whose role applies to a crate; {@code userId} is null when nobody is responsible. */
  public record Responsible(UUID userId, boolean admin) {}
  private record Cached(Map<UUID, AccessRole> roles, long loadedAt) {}

  /** Permissions are read for every model request. Another node sees a changed role after this time at the latest. */
  private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(5);

  private final JdbcTemplate jdbc;
  private volatile Cached cache;

  public RoleStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  /** All roles by id, the Default role first and then by name. */
  public Map<UUID, AccessRole> all() {
    var cached = cache;
    if (cached != null && System.nanoTime() - cached.loadedAt() < CACHE_NANOS) return cached.roles();
    var loaded = load();
    cache = new Cached(loaded, System.nanoTime());
    return loaded;
  }

  private Map<UUID, AccessRole> load() {
    var models = grouped("select role_id, model_id from access_role_model", UUID.class);
    var connectors = grouped("select role_id, connector from access_role_connector", String.class);
    var values = grouped("select role_id, claim_value from access_role_oidc_mapping order by claim_value", String.class);
    var crates = new HashMap<UUID, Map<UUID, CrateMember.Role>>();
    jdbc.query("select role_id, crate_id, crate_role from access_role_crate", rs -> {
      crates.computeIfAbsent(rs.getObject(1, UUID.class), k -> new HashMap<>())
          .put(rs.getObject(2, UUID.class), CrateMember.Role.valueOf(rs.getString(3)));
    });
    var result = new LinkedHashMap<UUID, AccessRole>();
    jdbc.query("select * from access_role order by built_in desc, lower(name)", rs -> {
      UUID id = rs.getObject("id", UUID.class);
      var permissions = EnumSet.noneOf(Permission.class);
      for (Permission p : Permission.values()) if (rs.getBoolean(p.column())) permissions.add(p);
      var limits = new EnumMap<Limit, Long>(Limit.class);
      for (Limit l : Limit.values()) limits.put(l, rs.getLong(l.column()));
      result.put(id, new AccessRole(id, rs.getString("name"), rs.getString("description"), rs.getBoolean("built_in"), permissions, limits,
          AccessRole.ModelAccess.valueOf(rs.getString("model_access")), new HashSet<>(models.getOrDefault(id, List.of())),
          rs.getBoolean("all_connectors"),
          connectors.getOrDefault(id, List.of()).stream().map(ConnectorType::valueOf).collect(Collectors.toSet()),
          crates.get(id), values.get(id)));
    });
    return Collections.unmodifiableMap(result);
  }

  private <T> Map<UUID, List<T>> grouped(String sql, Class<T> type) {
    var result = new HashMap<UUID, List<T>>();
    jdbc.query(sql, rs -> { result.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(rs.getObject(2, type)); });
    return result;
  }

  void insert(AccessRole role) {
    jdbc.update("insert into access_role(id, name, built_in) values (?, ?, ?)", role.id(), role.name(), role.builtIn());
    write(role);
  }

  void write(AccessRole role) {
    var columns = new ArrayList<String>(List.of("name", "description", "model_access", "all_connectors"));
    var args = new ArrayList<Object>(Arrays.asList(role.name(), role.description(), role.modelAccess().name(), role.allConnectors()));
    for (Permission p : Permission.values()) { columns.add(p.column()); args.add(role.allows(p)); }
    for (Limit l : Limit.values()) { columns.add(l.column()); args.add(role.limit(l)); }
    args.add(role.id());
    jdbc.update("update access_role set " + columns.stream().map(c -> c + " = ?").collect(Collectors.joining(", ")) + " where id = ?", args.toArray());
    for (String table : List.of("access_role_model", "access_role_connector", "access_role_crate", "access_role_oidc_mapping"))
      jdbc.update("delete from " + table + " where role_id = ?", role.id());
    for (UUID model : role.models()) jdbc.update("insert into access_role_model(role_id, model_id) values (?, ?)", role.id(), model);
    for (ConnectorType type : role.connectors()) jdbc.update("insert into access_role_connector(role_id, connector) values (?, ?)", role.id(), type.name());
    role.crates().forEach((crate, access) -> jdbc.update("insert into access_role_crate(role_id, crate_id, crate_role) values (?, ?, ?)", role.id(), crate, access.name()));
    for (String value : role.oidcValues()) jdbc.update("insert into access_role_oidc_mapping(role_id, claim_value) values (?, ?)", role.id(), value);
    changed();
  }

  void delete(UUID id) {
    jdbc.update("delete from access_role where id = ?", id);
    changed();
  }

  /** Forgets the cache now, and again when the transaction ends: until then others may have read the old state. */
  void changed() {
    cache = null;
    if (TransactionSynchronizationManager.isSynchronizationActive())
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override public void afterCompletion(int status) { cache = null; }
      });
  }

  public List<Assignment> assignments() {
    return jdbc.query("select user_id, role_id, origin from user_access_role", (rs, i) ->
        new Assignment(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), Origin.valueOf(rs.getString(3))));
  }

  public Set<UUID> roleIds(UUID userId) {
    return new HashSet<>(jdbc.queryForList("select distinct role_id from user_access_role where user_id = ?", UUID.class, userId));
  }

  /** Replaces the user's assignments of one origin; those of the other origin stay. */
  void assign(UUID userId, Origin origin, Collection<UUID> roleIds) {
    jdbc.update("delete from user_access_role where user_id = ? and origin = ?", userId, origin.name());
    for (UUID role : new LinkedHashSet<>(roleIds))
      jdbc.update("insert into user_access_role(user_id, role_id, origin) values (?, ?, ?)", userId, role, origin.name());
  }

  Optional<Boolean> admin(UUID userId) {
    return jdbc.queryForList("select role from app_user where id = ?", String.class, userId).stream().findFirst().map("ADMIN"::equals);
  }

  public Responsible responsible(UUID crateId) {
    return jdbc.query("select c.responsible_user_id, u.role from crate c left join app_user u on u.id = c.responsible_user_id where c.id = ?",
        (rs, i) -> new Responsible(rs.getObject(1, UUID.class), "ADMIN".equals(rs.getString(2))), crateId)
        .stream().findFirst().orElse(new Responsible(null, false));
  }

  long cratesOf(UUID userId) {
    return jdbc.queryForObject("select count(*) from crate where responsible_user_id = ? and status <> 'PURGING'", Long.class, userId);
  }

  /** Serializes changes that count something of this user, so that two at once cannot both take the last place. */
  void lockUser(UUID userId) { jdbc.queryForList("select id from app_user where id = ? for update", UUID.class, userId); }
  void lockCrate(UUID crateId) { jdbc.queryForList("select id from crate where id = ? for update", UUID.class, crateId); }

  /** Files in a crate's own bucket do not use up the built-in storage. */
  boolean ownStorage(UUID crateId) {
    return jdbc.queryForObject("select count(*) from crate_backend_settings where crate_id = ? and storage_mode = 'S3'", Long.class, crateId) > 0;
  }

  long storageOf(UUID userId) {
    return jdbc.queryForObject("select coalesce(sum(s.bytes), 0) from crate_storage_usage s join crate c on c.id = s.crate_id where c.responsible_user_id = ?", Long.class, userId);
  }

  public Map<UUID, Long> storageByCrate() {
    var result = new HashMap<UUID, Long>();
    jdbc.query("select crate_id, bytes from crate_storage_usage", rs -> { result.put(rs.getObject(1, UUID.class), rs.getLong(2)); });
    return result;
  }
}
