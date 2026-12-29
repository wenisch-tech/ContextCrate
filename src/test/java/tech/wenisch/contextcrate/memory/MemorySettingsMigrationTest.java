package tech.wenisch.contextcrate.memory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** The memory settings of existing crates move to their own table without changing. */
class MemorySettingsMigrationTest {
  @Test
  void theMemorySettingsMoveToTheirOwnTable() {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:memory-settings-migration-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    Flyway.configure().dataSource(source).target("60").load().migrate();
    var jdbc = new JdbcTemplate(source);
    jdbc.execute("set referential_integrity false");
    UUID memory = UUID.randomUUID(), documents = UUID.randomUUID();
    crate(jdbc, memory, "MEMORY");
    crate(jdbc, documents, "DOCUMENT");
    jdbc.update("update crate_rag_settings set memory_mode = 'token-budget', memory_last_k = 9, memory_token_budget = 900,"
        + " memory_tokenizer = 'cl100k_base', memory_sessions_enabled = true, memory_entity_source = 'agent',"
        + " memory_facts_enabled = true where crate_id = ?", memory);

    Flyway.configure().dataSource(source).load().migrate();

    var moved = jdbc.queryForList("select * from crate_memory_settings");
    assertThat(moved).hasSize(1);
    assertThat(moved.getFirst()).containsEntry("crate_id", memory).containsEntry("recall_mode", "token-budget")
        .containsEntry("last_k", 9).containsEntry("token_budget", 900).containsEntry("tokenizer", "cl100k_base")
        .containsEntry("sessions_enabled", true).containsEntry("entity_source", "agent")
        .containsEntry("facts_enabled", true).containsEntry("relations_enabled", false).containsEntry("hop_depth", 2);
  }

  private static void crate(JdbcTemplate jdbc, UUID id, String kind) {
    jdbc.update("insert into crate (id, name, status, active_index_generation, created_at, updated_at, kind)"
        + " values (?,?,'ACTIVE',1,current_timestamp,current_timestamp,?)", id, kind, kind);
    jdbc.update("insert into crate_rag_settings (crate_id, strict_grounding, allow_client_history, inline_citations,"
        + " structured_sources, retrieval_mode, retrieval_strategy, proposition_failure_policy, source_limit)"
        + " values (?, false, true, true, true, 'hybrid', 'standard', 'fail-indexing', 5)", id);
  }
}
