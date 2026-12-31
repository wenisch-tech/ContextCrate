package tech.wenisch.contextcrate.role;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * An upgrade changes nobody's rights. Runs on H2, and on PostgreSQL as well when CONTEXTCRATE_TEST_POSTGRES_URL names an empty
 * database (user and password as URL parameters).
 */
class AccessRoleMigrationTest {
  static Stream<Arguments> databases() {
    var urls = new ArrayList<String>(List.of(""));
    String postgres = System.getenv("CONTEXTCRATE_TEST_POSTGRES_URL");
    if (postgres != null && !postgres.isBlank()) urls.add(postgres);
    return urls.stream().flatMap(url -> Stream.of("EVERYONE", "ADMINS_ONLY", "ENTITLED_USERS").map(mode -> Arguments.of(url, mode)));
  }

  @ParameterizedTest
  @MethodSource("databases")
  void theOldPoliciesBecomeRoles(String url, String mode) {
    String schema = "roles_" + UUID.randomUUID().toString().replace("-", "");
    var source = url.isEmpty()
        ? new DriverManagerDataSource("jdbc:h2:mem:" + schema + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")
        : new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
    var flyway = Flyway.configure().dataSource(source);
    if (!url.isEmpty()) flyway.defaultSchema(schema);
    flyway.target("62").load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID entitled = user(jdbc, "entitled@example.test", "USER", true), plain = user(jdbc, "plain@example.test", "USER", false);
    UUID crate = UUID.randomUUID();
    jdbc.update("insert into crate (id, name, status, active_index_generation, created_at, updated_at, kind, created_by)"
        + " values (?,'Old','ACTIVE',1,current_timestamp,current_timestamp,'DOCUMENT',?)", crate, plain);
    jdbc.update("update system_setting set crate_creation_mode = ?, allow_custom_endpoints = false, allow_custom_storage = true,"
        + " allow_custom_search_backend = false, allow_crate_system_prompts = true", mode);

    flyway.target("latest").load().migrate();

    var role = jdbc.queryForMap("select * from access_role where id = ?", AccessRole.DEFAULT_ID);
    assertThat(role).containsEntry("name", "Default").containsEntry("built_in", true)
        .containsEntry("allow_create_crates", mode.equals("EVERYONE")).containsEntry("allow_add_members", true)
        .containsEntry("allow_custom_endpoints", false).containsEntry("allow_custom_storage", true).containsEntry("allow_custom_search", false)
        .containsEntry("allow_system_prompts", true).containsEntry("allow_built_in_storage", true).containsEntry("model_access", "ALL");
    for (Limit limit : Limit.values()) assertThat(role).containsEntry(limit.column(), 0L);

    var creators = jdbc.queryForList("select user_id from user_access_role ur join access_role r on r.id = ur.role_id where r.name = 'Crate creators' and r.allow_create_crates", UUID.class);
    assertThat(creators).isEqualTo(mode.equals("ENTITLED_USERS") ? List.of(entitled) : List.of());
    assertThat(jdbc.queryForObject("select responsible_user_id from crate where id = ?", UUID.class, crate)).isEqualTo(plain);

    // The store reads what the migration wrote.
    var store = new RoleStore(jdbc);
    var permissions = new PermissionService(store);
    assertThat(permissions.forUser(plain).allows(Permission.CREATE_CRATES)).isEqualTo(mode.equals("EVERYONE"));
    assertThat(permissions.forUser(entitled).allows(Permission.CREATE_CRATES)).isEqualTo(!mode.equals("ADMINS_ONLY"));
    assertThat(permissions.forCrate(crate).allows(Permission.CUSTOM_ENDPOINTS)).isFalse();

    // The files of a crate add up, a replaced one counts once.
    var ledger = new StorageLedger(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
    ledger.stored(crate, "crates/" + crate + "/a", 100);
    ledger.stored(crate, "crates/" + crate + "/b", 50);
    ledger.stored(crate, "crates/" + crate + "/a", 70);
    assertThat(permissions.storage(plain)).isEqualTo(120);
    ledger.deleted(crate, "crates/" + crate + "/b");
    assertThat(permissions.storage(plain)).isEqualTo(70);
    ledger.deletedPrefix(crate, "crates/" + crate);
    assertThat(permissions.storage(plain)).isZero();
    if (!url.isEmpty()) jdbc.execute("drop schema " + schema + " cascade");
  }

  private static UUID user(JdbcTemplate jdbc, String email, String role, boolean creates) {
    UUID id = UUID.randomUUID();
    jdbc.update("insert into app_user (id, email, password_hash, role, password_change_required, can_create_crates, enabled, created_at)"
        + " values (?,?,'x',?,false,?,true,current_timestamp)", id, email, role, creates);
    return id;
  }
}
