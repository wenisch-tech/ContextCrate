package tech.wenisch.contextcrate.memory;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.domain.AuditLog;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.graph.GraphModel;
import tech.wenisch.contextcrate.repository.AuditLogRepository;

/**
 * The records as people see and edit them. A fact that is added, corrected or confirmed here is marked as confirmed,
 * and a later statement that disagrees with it becomes a question instead of replacing it. Audit rows name the record
 * or fact, never the value.
 */
@Service
public class MemoryRecordService {
  /** One row of the record list. */
  public record Summary(UUID id, String name, String type, String typeLabel, List<String> aliases, long mentions,
      Instant firstSeen, Instant lastSeen, long facts) {}

  public record Alias(String alias, String normalized, boolean manual) {}

  /**
   * @param current facts that hold or are disputed
   * @param history outdated and corrected facts
   * @param incoming facts of other records that point to this one
   */
  public record Card(Summary record, List<Alias> aliases, List<MemoryStructureService.Field> fields,
      List<MemoryFactService.Fact> current, List<MemoryFactService.Fact> history, List<MemoryFactService.Fact> incoming) {}

  /** @param targets every field and predicate that another one can be merged into, with its name */
  public record Predicates(List<PredicateResolutionService.Predicate> predicates,
      List<PredicateResolutionService.Question> questions, java.util.Map<String, String> targets) {}

  private final JdbcTemplate jdbc;
  private final MemoryService memory;
  private final MemoryStructureService structure;
  private final MemoryFactService facts;
  private final EntityResolutionService entities;
  private final AuditLogRepository audits;
  private final PredicateResolutionService predicates;
  private final MemoryGraphService graph;

  public MemoryRecordService(JdbcTemplate jdbc, MemoryService memory, MemoryStructureService structure,
      MemoryFactService facts, EntityResolutionService entities, AuditLogRepository audits,
      PredicateResolutionService predicates, MemoryGraphService graph) {
    this.predicates = predicates;
    this.graph = graph;
    this.jdbc = jdbc;
    this.memory = memory;
    this.structure = structure;
    this.facts = facts;
    this.entities = entities;
    this.audits = audits;
  }

  // ---- structure -------------------------------------------------------------------------------

  public List<MemoryStructureService.Type> types(UUID crateId) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    return structure.types(crateId);
  }

  public MemoryStructureService.Usage usage(UUID crateId) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    return structure.usage(crateId);
  }

  public List<MemoryStructureService.Type> saveStructure(UUID crateId, List<MemoryStructureService.Type> types) {
    memory.requireMemory(crateId, CrateMember.Role.OWNER);
    var saved = structure.save(crateId, types);
    audit(crateId, "MEMORY_STRUCTURE_UPDATED", crateId.toString());
    return saved;
  }

  // ---- read ------------------------------------------------------------------------------------

  /**
   * @param query part of a name or alias, or blank
   * @param type a type key, or blank
   * @param sort {@code name}, {@code seen} (default) or {@code mentions}
   */
  public List<Summary> records(UUID crateId, String query, String type, String sort) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    // The user always has a record, so that facts can be entered before an agent stores any.
    entities.locked(crateId, () -> facts.user(crateId));
    String needle = query == null ? "" : GraphModel.normalize(query);
    Comparator<Summary> order = "name".equals(sort) ? Comparator.comparing((Summary s) -> s.name().toLowerCase(Locale.ROOT))
        : "mentions".equals(sort) ? Comparator.comparingLong(Summary::mentions).reversed()
        : Comparator.comparing((Summary s) -> s.lastSeen() == null ? Instant.EPOCH : s.lastSeen()).reversed();
    return summaries(crateId, null).stream()
        .filter(s -> type == null || type.isBlank() || s.type().equals(type))
        .filter(s -> needle.isEmpty() || GraphModel.normalize(s.name()).contains(needle)
            || s.aliases().stream().anyMatch(a -> GraphModel.normalize(a).contains(needle)))
        .sorted(order).toList();
  }

  public Card card(UUID crateId, UUID id) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    var record = summaries(crateId, id).stream().findFirst()
        .orElseThrow(() -> new NoSuchElementException("No record " + id + " exists in this crate."));
    var aliases = jdbc.query("select alias, normalized_alias, manual from memory_entity_alias where entity_id = ? order by alias",
        (rs, i) -> new Alias(rs.getString(1), rs.getString(2), rs.getBoolean(3)), id);
    var all = facts.factsOf(crateId, id);
    return new Card(record, aliases, structure.fields(crateId, record.type()),
        all.stream().filter(f -> "current".equals(f.status()) || "disputed".equals(f.status())).toList(),
        all.stream().filter(f -> "outdated".equals(f.status()) || "corrected".equals(f.status())).toList(),
        facts.pointingTo(crateId, id));
  }

  private List<Summary> summaries(UUID crateId, UUID only) {
    var labels = new java.util.HashMap<String, String>();
    structure.types(crateId).forEach(t -> labels.put(t.type(), t.label()));
    var aliases = new java.util.HashMap<UUID, List<String>>();
    jdbc.query("select entity_id, alias from memory_entity_alias where crate_id = ? order by alias",
        rs -> { aliases.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(rs.getString(2)); }, crateId);
    var counts = new java.util.HashMap<UUID, Long>();
    jdbc.query("select entity_id, count(*) from memory_fact where crate_id = ? and status in ('current','disputed')"
        + " group by entity_id", rs -> { counts.put(rs.getObject(1, UUID.class), rs.getLong(2)); }, crateId);
    var seen = new java.util.HashMap<UUID, Object[]>();
    jdbc.query("select m.entity_id, count(*), min(d.created_at), max(d.created_at) from memory_entity_mention m"
        + " join normalized_document d on d.id = m.entry_id where m.crate_id = ? and m.entity_id is not null group by m.entity_id",
        rs -> { seen.put(rs.getObject(1, UUID.class), new Object[] {rs.getLong(2), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant()}); }, crateId);
    // Facts about the user come from entries that do not mention anyone by name.
    jdbc.query("select f.entity_id, count(distinct s.entry_id), min(d.created_at), max(d.created_at) from memory_fact f"
        + " join memory_fact_source s on s.fact_id = f.id join normalized_document d on d.id = s.entry_id"
        + " where f.crate_id = ? and f.entity_id = ? group by f.entity_id",
        rs -> { seen.put(rs.getObject(1, UUID.class), new Object[] {rs.getLong(2), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant()}); },
        crateId, MemoryFactService.userId(crateId));
    String where = only == null ? "" : " and id = ?";
    Object[] arguments = only == null ? new Object[] {crateId} : new Object[] {crateId, only};
    return jdbc.query("select id, name, type from memory_entity where crate_id = ?" + where, (rs, i) -> {
      UUID id = rs.getObject(1, UUID.class);
      String type = rs.getString(3);
      var dates = seen.get(id);
      return new Summary(id, rs.getString(2), type, labels.getOrDefault(type, "Other"), aliases.getOrDefault(id, List.of()),
          dates == null ? 0 : (long) dates[0], dates == null ? null : (Instant) dates[1],
          dates == null ? null : (Instant) dates[2], counts.getOrDefault(id, 0L));
    }, arguments);
  }

  // ---- records ---------------------------------------------------------------------------------

  public UUID create(UUID crateId, String name, String type) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    String clean = name(name);
    String key = editableType(crateId, type);
    UUID id = entities.locked(crateId, () -> {
      UUID created = UUID.randomUUID();
      jdbc.update("insert into memory_entity (id, crate_id, name, type, created_at, manual) values (?,?,?,?,?,true)",
          created, crateId, clean, key, Timestamp.from(Instant.now()));
      manualAlias(crateId, created, clean);
      return created;
    });
    audit(crateId, "MEMORY_RECORD_CREATED", id.toString());
    return id;
  }

  public void rename(UUID crateId, UUID id, String name) {
    edit(crateId, id, "MEMORY_RECORD_RENAMED", () -> {
      String clean = name(name);
      manualAlias(crateId, id, clean);
      jdbc.update("update memory_entity set name = ?, manual = true where id = ?", clean, id);
    });
  }

  /** Facts whose field the new type lacks become loose sentences. */
  public void retype(UUID crateId, UUID id, String type) {
    edit(crateId, id, "MEMORY_RECORD_RETYPED", () -> {
      jdbc.update("update memory_entity set type = ? where id = ?", editableType(crateId, type), id);
      structure.loosenFacts(crateId, structure.types(crateId));
    });
  }

  public void addAlias(UUID crateId, UUID id, String alias) {
    edit(crateId, id, "MEMORY_ALIAS_ADDED", () -> manualAlias(crateId, id, name(alias)));
  }

  public void removeAlias(UUID crateId, UUID id, String normalized) {
    edit(crateId, id, "MEMORY_ALIAS_REMOVED", () -> {
      String current = jdbc.queryForObject("select name from memory_entity where id = ?", String.class, id);
      if (EntityNames.normalize(current).equals(normalized))
        throw new IllegalArgumentException("The alias of the record's own name cannot be removed; rename the record first");
      jdbc.update("delete from memory_entity_alias where entity_id = ? and normalized_alias = ?", id, normalized);
    });
  }

  /** Removes a record that no entry mentions, such as one added by hand by mistake, with its facts. */
  public void delete(UUID crateId, UUID id) {
    edit(crateId, id, "MEMORY_RECORD_DELETED", () -> {
      if (id.equals(MemoryFactService.userId(crateId))) throw new IllegalArgumentException("The user's record cannot be removed");
      if (jdbc.queryForObject("select count(*) from memory_entity_mention where entity_id = ?", Long.class, id) > 0)
        throw new IllegalStateException("Entries mention this record; forget them to remove it");
      jdbc.update("delete from memory_entity where id = ?", id);
    });
  }

  // ---- facts -----------------------------------------------------------------------------------

  public UUID addFact(UUID crateId, UUID recordId, String field, String value, String statement) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    UUID id = facts.add(crateId, recordId, field, value, statement, MemoryService.actor());
    audit(crateId, "MEMORY_FACT_ADDED", id.toString());
    return id;
  }

  public void confirm(UUID crateId, UUID factId, String version) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    facts.confirm(crateId, factId, version, MemoryService.actor());
    audit(crateId, "MEMORY_FACT_CONFIRMED", factId.toString());
  }

  /** The stored value was never true. */
  public UUID correct(UUID crateId, UUID factId, String version, String value, String statement) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    UUID id = facts.correct(crateId, factId, version, value, statement, MemoryService.actor());
    audit(crateId, "MEMORY_FACT_CORRECTED", factId.toString());
    return id;
  }

  /** The stored value was true and no longer is. */
  public void end(UUID crateId, UUID factId, String version) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    facts.close(crateId, factId, version, MemoryService.actor());
    audit(crateId, "MEMORY_FACT_ENDED", factId.toString());
  }

  public void deleteFact(UUID crateId, UUID factId, String version) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    facts.delete(crateId, factId, version);
    audit(crateId, "MEMORY_FACT_DELETED", factId.toString());
  }

  // ---- connections -----------------------------------------------------------------------------

  /** Connects a record to another one by hand. */
  public UUID connect(UUID crateId, UUID recordId, String predicate, UUID objectId, String statement) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    UUID id = facts.connect(crateId, recordId, predicate, objectId, statement, MemoryService.actor());
    audit(crateId, "MEMORY_FACT_ADDED", id.toString());
    return id;
  }

  public Predicates predicates(UUID crateId) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    return new Predicates(predicates.list(crateId), predicates.questions(crateId), predicates.targets(crateId));
  }

  /** @param answer same, inverse or different */
  public void answerPredicate(UUID crateId, UUID questionId, String answer) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    facts.answerPredicate(crateId, questionId, answer);
    audit(crateId, "MEMORY_PREDICATE_ANSWERED", questionId.toString());
  }

  public void mergePredicates(UUID crateId, String predicate, String into, boolean inverse) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    facts.mergePredicates(crateId, predicate, into, inverse);
    audit(crateId, "MEMORY_PREDICATE_MERGED", crateId.toString());
  }

  public void removePredicateAlias(UUID crateId, String alias) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    facts.removePredicateAlias(crateId, alias);
    audit(crateId, "MEMORY_PREDICATE_ALIAS_REMOVED", crateId.toString());
  }

  public MemoryGraphService.View graph(UUID crateId) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    return graph.view(crateId);
  }

  public MemoryGraphService.Detail graphRecord(UUID crateId, UUID recordId) {
    memory.requireMemory(crateId, CrateMember.Role.VIEWER);
    return graph.detail(crateId, recordId);
  }

  // ---- internals -------------------------------------------------------------------------------

  private void edit(UUID crateId, UUID id, String action, Runnable work) {
    memory.requireMemory(crateId, CrateMember.Role.EDITOR);
    entities.locked(crateId, () -> {
      if (jdbc.queryForObject("select count(*) from memory_entity where id = ? and crate_id = ?", Long.class, id, crateId) == 0)
        throw new NoSuchElementException("No record " + id + " exists in this crate.");
      if (id.equals(MemoryFactService.userId(crateId)) && !action.startsWith("MEMORY_ALIAS"))
        if (!"MEMORY_RECORD_DELETED".equals(action)) throw new IllegalArgumentException("The user's record keeps its name and type");
      work.run();
      return null;
    });
    audit(crateId, action, id.toString());
  }

  private String editableType(UUID crateId, String type) {
    String key = structure.resolveType(crateId, type);
    if (MemoryStructureService.USER.equals(key)) throw new IllegalArgumentException("There is only one user record");
    return key;
  }

  private static String name(String name) {
    String clean = name == null ? "" : name.strip();
    if (clean.isEmpty() || EntityNames.normalize(clean).isEmpty()) throw new IllegalArgumentException("A name is required");
    if (clean.length() > EntityResolutionService.MAX_NAME) throw new IllegalArgumentException("The name is too long");
    return clean;
  }

  private void manualAlias(UUID crateId, UUID id, String alias) {
    String normalized = EntityNames.normalize(alias);
    if (jdbc.update("update memory_entity_alias set alias = ?, manual = true where entity_id = ? and normalized_alias = ?",
        alias, id, normalized) == 0)
      jdbc.update("insert into memory_entity_alias (entity_id, crate_id, alias, normalized_alias, manual) values (?,?,?,?,true)",
          id, crateId, alias, normalized);
  }

  private void audit(UUID crateId, String action, String subject) {
    audits.save(new AuditLog(crateId, MemoryService.actor(), action, subject, "Memory record edited"));
  }
}
