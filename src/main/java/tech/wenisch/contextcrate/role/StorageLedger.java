package tech.wenisch.contextcrate.role;

import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Remembers the size of every file in the built-in storage. Files do not disappear when a transaction is rolled back, so every
 * change commits on its own; that also keeps a long fetch from blocking the row that adds up a crate.
 */
@Component
public class StorageLedger {
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;

  public StorageLedger(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactions);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** The recorded size of a file, 0 when there is none. */
  public long length(String key) {
    return jdbc.queryForList("select length from crate_artifact where artifact_key = ?", Long.class, key).stream().findFirst().orElse(0L);
  }

  public void stored(UUID crateId, String key, long length) {
    try {
      store(crateId, key, length);
    } catch (DuplicateKeyException another) {
      // The crate's first two files arrived at once; now the row exists.
      store(crateId, key, length);
    }
  }

  private void store(UUID crateId, String key, long length) {
    transaction.executeWithoutResult(status -> {
      // Locks the crate's row first, so that everything else happens one after the other.
      if (add(crateId, 0) == 0) jdbc.update("insert into crate_storage_usage(crate_id, bytes) values (?, 0)", crateId);
      long previous = length(key);
      if (jdbc.update("update crate_artifact set length = ? where artifact_key = ?", length, key) == 0)
        jdbc.update("insert into crate_artifact(artifact_key, crate_id, length) values (?, ?, ?)", key, crateId, length);
      add(crateId, length - previous);
    });
  }

  public void deleted(UUID crateId, String key) {
    transaction.executeWithoutResult(status -> {
      add(crateId, 0);
      long previous = length(key);
      if (jdbc.update("delete from crate_artifact where artifact_key = ?", key) > 0) add(crateId, -previous);
    });
  }

  public void deletedPrefix(UUID crateId, String prefix) {
    transaction.executeWithoutResult(status -> {
      add(crateId, 0);
      jdbc.update("delete from crate_artifact where crate_id = ? and substring(artifact_key, 1, ?) = ?", crateId, prefix.length(), prefix);
      jdbc.update("update crate_storage_usage set bytes = (select coalesce(sum(length), 0) from crate_artifact where crate_id = ?) where crate_id = ?", crateId, crateId);
    });
  }

  private int add(UUID crateId, long bytes) {
    return jdbc.update("update crate_storage_usage set bytes = bytes + ? where crate_id = ?", bytes, crateId);
  }
}
