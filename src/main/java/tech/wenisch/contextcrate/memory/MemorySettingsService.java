package tech.wenisch.contextcrate.memory;

import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wenisch.contextcrate.domain.MemorySettings;
import tech.wenisch.contextcrate.repository.MemorySettingsRepository;

/** The settings of an agent memory. Permissions are checked by the callers. */
@Service
public class MemorySettingsService {
  private final MemorySettingsRepository settings;

  public MemorySettingsService(MemorySettingsRepository settings) {
    this.settings = settings;
  }

  /** The stored settings or the defaults; the defaults are not stored until saved. */
  @Transactional(readOnly = true)
  public MemorySettings current(UUID crateId) {
    return settings.findById(crateId).orElseGet(() -> new MemorySettings(crateId));
  }

  @Transactional
  public MemorySettings updateMode(UUID crateId, String mode, int lastK) {
    return change(crateId, value -> value.updateMode(mode, lastK));
  }

  @Transactional
  public MemorySettings updateTokens(UUID crateId, int budget, String tokenizer) {
    return change(crateId, value -> value.updateTokens(budget, tokenizer));
  }

  @Transactional
  public MemorySettings updateSessions(UUID crateId, boolean enabled) {
    return change(crateId, value -> value.updateSessions(enabled));
  }

  @Transactional
  public MemorySettings updateWaitForStore(UUID crateId, boolean wait) {
    return change(crateId, value -> value.updateWaitForStore(wait));
  }

  @Transactional
  public MemorySettings updateEntitySource(UUID crateId, String source) {
    return change(crateId, value -> value.updateEntitySource(source));
  }

  @Transactional
  public MemorySettings updateFacts(UUID crateId, boolean enabled) {
    return change(crateId, value -> value.updateFacts(enabled));
  }

  @Transactional
  public MemorySettings updateConnections(UUID crateId, boolean relations, int hopDepth, int maxPaths) {
    return change(crateId, value -> value.updateConnections(relations, hopDepth, maxPaths));
  }

  private MemorySettings change(UUID crateId, Consumer<MemorySettings> change) {
    var value = current(crateId);
    change.accept(value);
    return settings.save(value);
  }
}
