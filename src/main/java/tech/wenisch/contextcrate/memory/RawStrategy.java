package tech.wenisch.contextcrate.memory;

import java.util.List;
import org.springframework.stereotype.Component;

/** Stores exactly what was sent. */
@Component
public class RawStrategy implements MemoryWriteStrategy {
  static final String NAME = "raw";

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public List<MemoryService.StoreRequest> records(MemoryService.StoreRequest request) {
    return List.of(request);
  }
}
