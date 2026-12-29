package tech.wenisch.contextcrate.web;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import tech.wenisch.contextcrate.memory.EntityResolutionService;
import tech.wenisch.contextcrate.memory.MemoryFactService;
import tech.wenisch.contextcrate.memory.MemoryRecordService;
import tech.wenisch.contextcrate.memory.MemoryStructureService;
import tech.wenisch.contextcrate.memory.MemoryService;

/** The known names and facts of a memory crate and the open questions about them. */
@RestController
@RequestMapping("/api/v1/crates/{crateId}/memory")
public class MemoryEntityApiController {
  private final MemoryService memory;

  private final MemoryRecordService records;

  public MemoryEntityApiController(MemoryService memory, MemoryRecordService records) {
    this.memory = memory;
    this.records = records;
  }

  public record NewRecord(String name, String type) {}
  public record RecordChange(String name, String type) {}
  public record AliasRequest(String alias) {}
  /** A field and value, a sentence, or a connection to the record {@code objectId} by {@code predicate}. */
  public record NewFact(String field, String value, String statement, String predicate, UUID objectId) {}
  public record Merge(String predicate, String into, boolean inverse) {}
  /** {@code answer} is same, inverse or different. */
  public record PredicateAnswer(String answer) {}
  /** {@code version} is the fact as the caller saw it, from the record. */
  public record FactChange(String version, String value, String statement) {}
  public record Created(UUID id) {}

  @GetMapping("/structure")
  public List<MemoryStructureService.Type> structure(@PathVariable UUID crateId) {
    return records.types(crateId);
  }

  @PutMapping("/structure")
  public List<MemoryStructureService.Type> structure(@PathVariable UUID crateId,
      @RequestBody List<MemoryStructureService.Type> types) {
    return records.saveStructure(crateId, types);
  }

  @GetMapping("/records")
  public List<MemoryRecordService.Summary> records(@PathVariable UUID crateId,
      @RequestParam(required = false) String q, @RequestParam(required = false) String type,
      @RequestParam(required = false) String sort) {
    return records.records(crateId, q, type, sort);
  }

  @GetMapping("/records/{id}")
  public MemoryRecordService.Card record(@PathVariable UUID crateId, @PathVariable UUID id) {
    return records.card(crateId, id);
  }

  @PostMapping("/records")
  public Created create(@PathVariable UUID crateId, @RequestBody NewRecord request) {
    return new Created(records.create(crateId, request.name(), request.type()));
  }

  @PatchMapping("/records/{id}")
  public void change(@PathVariable UUID crateId, @PathVariable UUID id, @RequestBody RecordChange change) {
    if (change.name() != null) records.rename(crateId, id, change.name());
    if (change.type() != null) records.retype(crateId, id, change.type());
  }

  @DeleteMapping("/records/{id}")
  public void delete(@PathVariable UUID crateId, @PathVariable UUID id) {
    records.delete(crateId, id);
  }

  @PostMapping("/records/{id}/aliases")
  public void addAlias(@PathVariable UUID crateId, @PathVariable UUID id, @RequestBody AliasRequest request) {
    records.addAlias(crateId, id, request.alias());
  }

  @DeleteMapping("/records/{id}/aliases/{normalized}")
  public void removeAlias(@PathVariable UUID crateId, @PathVariable UUID id, @PathVariable String normalized) {
    records.removeAlias(crateId, id, normalized);
  }

  @PostMapping("/records/{id}/facts")
  public Created addFact(@PathVariable UUID crateId, @PathVariable UUID id, @RequestBody NewFact fact) {
    if (fact.objectId() != null)
      return new Created(records.connect(crateId, id, fact.predicate() == null ? fact.field() : fact.predicate(),
          fact.objectId(), fact.statement()));
    return new Created(records.addFact(crateId, id, fact.field(), fact.value(), fact.statement()));
  }

  @PostMapping("/facts/{factId}/confirm")
  public void confirm(@PathVariable UUID crateId, @PathVariable UUID factId, @RequestBody FactChange change) {
    records.confirm(crateId, factId, change.version());
  }

  @PostMapping("/facts/{factId}/correct")
  public Created correct(@PathVariable UUID crateId, @PathVariable UUID factId, @RequestBody FactChange change) {
    return new Created(records.correct(crateId, factId, change.version(), change.value(), change.statement()));
  }

  @PostMapping("/facts/{factId}/end")
  public void end(@PathVariable UUID crateId, @PathVariable UUID factId, @RequestBody FactChange change) {
    records.end(crateId, factId, change.version());
  }

  @DeleteMapping("/facts/{factId}")
  public void deleteFact(@PathVariable UUID crateId, @PathVariable UUID factId, @RequestParam String version) {
    records.deleteFact(crateId, factId, version);
  }

  @GetMapping("/predicates")
  public MemoryRecordService.Predicates predicates(@PathVariable UUID crateId) {
    return records.predicates(crateId);
  }

  @PostMapping("/predicates/merge")
  public void merge(@PathVariable UUID crateId, @RequestBody Merge merge) {
    records.mergePredicates(crateId, merge.predicate(), merge.into(), merge.inverse());
  }

  @DeleteMapping("/predicates/aliases/{alias}")
  public void removePredicateAlias(@PathVariable UUID crateId, @PathVariable String alias) {
    records.removePredicateAlias(crateId, alias);
  }

  @PostMapping("/predicate-questions/{questionId}/resolve")
  public void answer(@PathVariable UUID crateId, @PathVariable UUID questionId, @RequestBody PredicateAnswer answer) {
    records.answerPredicate(crateId, questionId, answer.answer());
  }

  @GetMapping("/graph")
  public tech.wenisch.contextcrate.memory.MemoryGraphService.View graph(@PathVariable UUID crateId) {
    return records.graph(crateId);
  }

  @GetMapping("/graph/entities/{recordId}")
  public tech.wenisch.contextcrate.memory.MemoryGraphService.Detail graphRecord(@PathVariable UUID crateId,
      @PathVariable UUID recordId) {
    return records.graphRecord(crateId, recordId);
  }

  public record Entities(List<EntityResolutionService.Entity> entities, List<EntityResolutionService.Resolved> pending) {}

  /** Either {@code entityId} or {@code createNew}. */
  public record Answer(UUID entityId, boolean createNew) {}

  public record Facts(List<MemoryFactService.Fact> facts, List<MemoryFactService.Conflict> conflicts) {}

  /** Either {@code currentFactId} or {@code bothTrue}. */
  public record ConflictAnswer(UUID currentFactId, boolean bothTrue) {}

  @GetMapping("/facts")
  public Facts facts(@PathVariable UUID crateId) {
    return new Facts(memory.allFacts(crateId), memory.openConflicts(crateId));
  }

  @PostMapping("/conflicts/{conflictId}/resolve")
  public MemoryFactService.Conflict resolveConflict(@PathVariable UUID crateId, @PathVariable UUID conflictId,
      @RequestBody ConflictAnswer answer) {
    return memory.resolveConflict(crateId, conflictId, answer.currentFactId(), answer.bothTrue());
  }

  @GetMapping("/entities")
  public Entities entities(@PathVariable UUID crateId) {
    return new Entities(memory.entities(crateId), memory.pendingEntities(crateId));
  }

  @PostMapping("/entity-mentions/{mentionId}/resolve")
  public EntityResolutionService.Resolved resolve(@PathVariable UUID crateId, @PathVariable UUID mentionId,
      @RequestBody Answer answer) {
    return memory.resolveEntity(crateId, mentionId, answer.entityId(), answer.createNew());
  }
}
