package tech.wenisch.contextcrate.memory;

import java.util.UUID;

/** One chat completion that writes or updates a conversation summary. */
public interface SummaryModel {
  /** @throws Exception when no model is available, it is unreachable or answers with an error */
  String complete(UUID crateId, String system, String user) throws Exception;

  /** @return the model name for the audit trail, or null when none is known */
  String name(UUID crateId);
}
