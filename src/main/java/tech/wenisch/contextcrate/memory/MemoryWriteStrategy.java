package tech.wenisch.contextcrate.memory;

import java.util.List;

/**
 * Maps one store call to the records that are saved. This is where later memory methods (summaries, fact
 * extraction, deduplication) plug in; the crate's {@code memory_strategy} setting selects one by {@link #name()}.
 */
public interface MemoryWriteStrategy {
  String name();

  /** @return the records to save, never empty; the first one is reported to the caller */
  List<MemoryService.StoreRequest> records(MemoryService.StoreRequest request);
}
