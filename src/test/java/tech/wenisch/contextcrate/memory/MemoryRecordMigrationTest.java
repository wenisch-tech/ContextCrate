package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Records written before types existed get one of the default types. */
class MemoryRecordMigrationTest {
  @Test
  void freeTextTypesAreMappedToTheDefaultTypes() {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:memory-migration-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    Flyway.configure().dataSource(source).target("58").load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID crate = UUID.randomUUID();
    jdbc.execute("set referential_integrity false");
    for (String type : new String[] {"PERSON", "SYSTEM", "LOCATION", "CONCEPT", "UNKNOWN"})
      jdbc.update("insert into memory_entity (id, crate_id, name, type, created_at) values (?,?,?,?,current_timestamp)",
          UUID.randomUUID(), crate, type, type);

    Flyway.configure().dataSource(source).load().migrate();

    assertThat(jdbc.queryForList("select name || '=' || type from memory_entity", String.class)).containsExactlyInAnyOrder(
        "PERSON=PERSON", "SYSTEM=PRODUCT", "LOCATION=PLACE", "CONCEPT=OTHER", "UNKNOWN=OTHER");
  }
}
