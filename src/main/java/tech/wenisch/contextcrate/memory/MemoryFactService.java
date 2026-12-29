package tech.wenisch.contextcrate.memory;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.ToIntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.graph.GraphModel;

/**
 * Facts about entities and what happens when a new one disagrees with a stored one. A fact with a field is handled by
 * that field's policy: {@code replace} moves the old value to history, {@code keep} does the same but keeps showing it,
 * {@code flag} marks both as disputed and asks the user. A relation connects a record to another one under a free
 * predicate and holds beside other relations. Loose facts are stored as current and compared later by
 * {@link FactComparisonJob}. The entries themselves are never changed; permissions are checked by {@link MemoryService}.
 */
@Service
public class MemoryFactService {
  private static final Logger log = LoggerFactory.getLogger(MemoryFactService.class);
  static final int MAX_FACTS = 20, MAX_VALUE = 500, MAX_STATEMENT = 1_000, MAX_BLOCK_CHARACTERS = 2_000;
  private static final Set<String> SELF = Set.of("", "user", "the user", "i", "me", "ich", "der user", "nutzer");
  public record Fact(UUID id, UUID entityId, String subject, String field, String value, String statement, String status,
      Instant validFrom, Instant validTo, UUID replacedBy, List<UUID> sources, boolean confirmed, boolean manual,
      String editedBy, String predicate, UUID objectId, String objectName) {
    /** Changes whenever the fact does, so that an edit of an outdated page can be refused. */
    @com.fasterxml.jackson.annotation.JsonProperty("version")
    public String version() {
      return Integer.toHexString(Objects.hash(status, field, value, statement, confirmed, replacedBy, predicate, objectId));
    }

    /** The field or predicate in words, or null for a loose fact. */
    @com.fasterxml.jackson.annotation.JsonProperty("relation")
    public String relation() {
      String key = field != null ? field : predicate;
      return key == null ? null : PredicateResolutionService.words(key);
    }

    /** The object's name: the record's current one when it is linked. */
    @com.fasterxml.jackson.annotation.JsonProperty("object")
    public String object() {
      return objectName != null ? objectName : value;
    }
  }

  public record Conflict(UUID id, String status, Fact first, Fact second) {}

  /** One line of connected records and the entries it comes from. */
  public record Connection(String path, List<UUID> sources) {}

  /**
   * What recall adds to the entries.
   *
   * @param block the known facts, open conflicts and connections, or empty
   * @param notes per entry what of it no longer holds
   * @param connections the connection lines that are part of the block
   */
  public record Knowledge(String block, Map<UUID, String> notes, List<Conflict> conflicts, int tokens, boolean asked,
      List<Connection> connections) {
    public static final Knowledge NONE = new Knowledge("", Map.of(), List.of(), 0, false, List.of());
  }

  /** One row while it is placed. */
  private record Row(UUID id, UUID crateId, UUID entityId, String field, String predicate, UUID objectId, String normalized,
      String time, Instant at) {}

  private final JdbcTemplate jdbc;
  private final MemorySettingsService settings;
  private final EntityResolutionService entities;
  private final MemoryStructureService structure;
  private final MemoryRecordFinder finder;
  private final PredicateResolutionService predicates;
  private final MemoryGraphService graph;

  public MemoryFactService(JdbcTemplate jdbc, MemorySettingsService settings, EntityResolutionService entities,
      MemoryStructureService structure, MemoryRecordFinder finder, PredicateResolutionService predicates,
      MemoryGraphService graph) {
    this.predicates = predicates;
    this.graph = graph;
    this.structure = structure;
    this.finder = finder;
    this.jdbc = jdbc;
    this.settings = settings;
    this.entities = entities;
  }

  /** True when facts are kept for this crate: switched on, and names are resolved. */
  public boolean active(UUID crateId) {
    var current = settings.current(crateId);
    return current.isFactsEnabled() && !"off".equals(current.getEntitySource());
  }

  /** True when facts can connect records. */
  public boolean relations(UUID crateId) {
    return active(crateId) && settings.current(crateId).isRelationsEnabled();
  }

  public boolean done(UUID entryId) {
    return Boolean.TRUE.equals(jdbc.queryForObject(
        "select memory_facts_done from normalized_document where id = ?", Boolean.class, entryId));
  }

  /** The built-in subject for facts about the human user; it has no alias and so never takes part in name matching. */
  static UUID userId(UUID crateId) {
    return UUID.nameUUIDFromBytes(("memory-user:" + crateId).getBytes(StandardCharsets.UTF_8));
  }

  static boolean isSelf(String subject) {
    return subject == null || SELF.contains(GraphModel.normalize(subject));
  }

  // ---- write -----------------------------------------------------------------------------------

  /**
   * Places the facts of one entry, after its names were resolved. Repeating it for a finished entry does nothing, so an
   * old entry cannot bring an old value back. Fail-open.
   *
   * @param complete false when the facts could not be obtained; the next store of the entry tries again
   */
  public void record(UUID crateId, UUID entryId, Instant at, List<MemoryExtractionService.FactInput> facts,
      boolean complete) {
    try {
      if (done(entryId)) return;
      boolean relations = relations(crateId);
      boolean all = entities.locked(crateId, () -> {
        boolean every = complete;
        int count = 0;
        for (var fact : facts) {
          if (count++ == MAX_FACTS) break;
          every &= insert(crateId, entryId, at, fact, relations);
        }
        return every;
      });
      if (all) jdbc.update("update normalized_document set memory_facts_done = true where id = ?", entryId);
    } catch (RuntimeException e) {
      log.warn("Recording memory facts failed: crate={}, entry={}: {}", crateId, entryId, e.toString());
    }
  }

  /**
   * Stores one statement as a field, as a relation between two records, or as a sentence.
   *
   * @return false when the subject could not be resolved
   */
  private boolean insert(UUID crateId, UUID entryId, Instant at, MemoryExtractionService.FactInput input, boolean relations) {
    String field = MemoryStructureService.fieldKey(input.field());
    String predicate = MemoryStructureService.fieldKey(input.predicate());
    String key = predicate.isEmpty() ? field : predicate;
    String wording = clip(predicate.isEmpty() ? input.field() : input.predicate(), 200);
    String subject = input.subject();
    String object = clip(input.object(), MAX_VALUE), value = clip(input.value(), MAX_VALUE);
    String statement = clip(input.statement(), MAX_STATEMENT);
    String time = input.time() == null ? "current" : input.time().strip().toLowerCase(Locale.ROOT);
    if (!"past".equals(time) && !"ended".equals(time)) time = "current";

    boolean known = false;
    if (relations && !key.isEmpty()) {
      var alias = predicates.alias(crateId, key);
      if (alias.isPresent() && !alias.get().inverse()) {
        key = alias.get().key();
        known = true;
      } else if (alias.isPresent()) {
        // "Corvus employs Anna" reads the other way; only a name can become the subject.
        String other = object.isEmpty() ? value : object;
        if (named(entryId, other)) {
          object = isSelf(subject) ? "user" : subject;
          subject = other;
          value = "";
          key = alias.get().key();
          known = true;
        }
      }
    }

    UUID entity = null, mention = null;
    if (isSelf(subject)) entity = user(crateId);
    else {
      var rows = mentions(entryId, subject);
      if (rows.isEmpty()) return false;
      entity = (UUID) rows.getFirst().get("entity_id");
      if (entity == null) mention = (UUID) rows.getFirst().get("id");
    }

    // A field counts only if the subject's type has it; for a pending name that is checked once it is answered.
    if (!known && !field.isEmpty() && (predicate.isEmpty() || entity != null && hasField(crateId, entity, field)))
      key = field;
    boolean isField = !key.isEmpty() && (entity != null ? hasField(crateId, entity, key)
        : key.equals(field) && predicate.isEmpty() || predicates.isField(crateId, key));

    UUID objectId = null, objectMention = null;
    if (relations) {
      // A field links its own value; an object that says something else is not that value.
      String name = object.isEmpty() || isField && !value.isEmpty() && !sameName(object, value) ? value : object;
      if (!name.isEmpty()) {
        if (!object.isEmpty() && isSelf(name)) objectId = user(crateId);
        else {
          var rows = mentions(entryId, name);
          if (!rows.isEmpty()) {
            objectId = (UUID) rows.getFirst().get("entity_id");
            if (objectId == null) objectMention = (UUID) rows.getFirst().get("id");
          }
        }
      }
    }
    boolean self = objectId != null && objectId.equals(entity);
    if (self) objectId = null;
    boolean relation = relations && !isField && !self && !key.isEmpty()
        && (!object.isEmpty() || objectId != null || objectMention != null);

    if (relation && !object.isEmpty()) value = object;
    if (isField && value.isEmpty()) value = object;
    if (isField && value.isEmpty() && !"ended".equals(time)) isField = false;
    if (statement.isEmpty() && isField) statement = PredicateResolutionService.words(key) + ": " + value;
    if (statement.isEmpty() && relation)
      statement = (isSelf(subject) ? "user" : subject) + " " + PredicateResolutionService.words(key) + " " + value;
    // Without connections a relation is still worth a sentence.
    if (statement.isEmpty() && !relations && !predicate.isEmpty() && !object.isEmpty())
      statement = (isSelf(subject) ? "user" : subject) + " " + wording + " " + object;
    if (statement.isEmpty()) return true;
    String normalized = GraphModel.normalize(isField || relation ? value : statement);
    if (normalized.isEmpty() && !"ended".equals(time)) return true;

    UUID id = UUID.randomUUID();
    jdbc.update("insert into memory_fact (id, crate_id, entity_id, mention_id, field, predicate, object_entity_id,"
        + " object_mention_id, wording, fact_value, statement, normalized, status, time_hint, valid_from, compared,"
        + " created_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", id, crateId, entity, mention, isField ? key : null,
        relation ? key : null, isField || relation ? objectId : null, isField || relation ? objectMention : null,
        (isField || relation) && !wording.isEmpty() ? wording : null, value.isEmpty() ? null : value, statement, normalized,
        "waiting", time, Timestamp.from(at), true, Timestamp.from(Instant.now()));
    addSource(crateId, id, entryId);
    if (entity != null)
      place(new Row(id, crateId, entity, isField ? key : null, relation ? key : null, isField || relation ? objectId : null,
          normalized, time, at));
    return true;
  }

  private List<Map<String, Object>> mentions(UUID entryId, String name) {
    return jdbc.queryForList("select id, entity_id from memory_entity_mention where entry_id = ? and normalized_name = ?"
        + " order by created_at", entryId, EntityNames.normalize(name));
  }

  private boolean named(UUID entryId, String name) {
    return !name.isBlank() && (isSelf(name) || !mentions(entryId, name).isEmpty());
  }

  private static boolean sameName(String one, String two) {
    return EntityNames.normalize(one).equals(EntityNames.normalize(two));
  }

  /** The record a typed value names, or null when none or several do. */
  private UUID recordNamed(UUID crateId, UUID subject, String name) {
    if (name.isEmpty() || isSelf(name)) return null;
    var found = subjects(crateId, name);
    return found.size() == 1 && !found.getFirst().equals(subject) ? found.getFirst() : null;
  }

  /** Links the field values that name exactly one record, for when relations are switched on. No model call. */
  public void linkValues(UUID crateId) {
    entities.locked(crateId, () -> {
      for (var row : jdbc.queryForList("select id, entity_id, fact_value from memory_fact where crate_id = ? and field is not"
          + " null and object_entity_id is null and entity_id is not null and fact_value is not null", crateId)) {
        UUID object = recordNamed(crateId, (UUID) row.get("entity_id"), (String) row.get("fact_value"));
        if (object != null) jdbc.update("update memory_fact set object_entity_id = ? where id = ?", object, row.get("id"));
      }
      return null;
    });
  }

  /** Places the facts that waited for a name the user has now answered. */
  public void attachWaiting(UUID crateId) {
    entities.locked(crateId, () -> {
      // Objects first, so that placing sees them.
      for (var row : jdbc.queryForList("select f.id, f.entity_id, f.field, f.predicate, f.status, f.normalized, f.time_hint,"
          + " f.valid_from, m.entity_id as object from memory_fact f join memory_entity_mention m on m.id ="
          + " f.object_mention_id where f.crate_id = ? and m.entity_id is not null order by f.valid_from, f.created_at",
          crateId)) {
        UUID id = (UUID) row.get("id"), entity = (UUID) row.get("entity_id"), object = (UUID) row.get("object");
        if (object.equals(entity)) object = null;
        jdbc.update("update memory_fact set object_entity_id = ?, object_mention_id = null where id = ?", object, id);
        if (object == null || entity == null || !"current".equals(row.get("status"))) continue;
        var same = same(new Row(id, crateId, entity, (String) row.get("field"), (String) row.get("predicate"), object,
            (String) row.get("normalized"), (String) row.get("time_hint"), instant(row.get("valid_from"))), false);
        if (!same.isEmpty()) merge(id, same.getFirst());
      }
      for (var row : jdbc.queryForList("select f.id, f.field, f.predicate, f.object_entity_id, f.object_mention_id,"
          + " f.statement, f.normalized, f.time_hint, f.valid_from, m.entity_id as subject from memory_fact f join"
          + " memory_entity_mention m on m.id = f.mention_id where f.crate_id = ? and f.status = 'waiting' and m.entity_id is"
          + " not null order by f.valid_from, f.created_at", crateId)) {
        UUID id = (UUID) row.get("id"), entity = (UUID) row.get("subject"), object = (UUID) row.get("object_entity_id");
        String field = (String) row.get("field"), predicate = (String) row.get("predicate"),
            normalized = (String) row.get("normalized");
        boolean connects = object != null || row.get("object_mention_id") != null;
        if (field != null && !hasField(crateId, entity, field)) {
          if (connects) {
            predicate = field;
            predicates.register(crateId, PredicateResolutionService.words(field));
          } else normalized = GraphModel.normalize((String) row.get("statement"));
          field = null;
        } else if (predicate != null && hasField(crateId, entity, predicate)) {
          field = predicate;
          predicate = null;
        }
        if (entity.equals(object)) {
          object = null;
          if (predicate != null) {
            predicate = null;
            normalized = GraphModel.normalize((String) row.get("statement"));
          }
        }
        jdbc.update("update memory_fact set entity_id = ?, mention_id = null, field = ?, predicate = ?, object_entity_id = ?,"
            + " normalized = ? where id = ?", entity, field, predicate, object, normalized, id);
        place(new Row(id, crateId, entity, field, predicate, object, normalized, (String) row.get("time_hint"),
            instant(row.get("valid_from"))));
      }
      // A relation merged while a name was open could not be turned round then.
      adopt(crateId, jdbc.queryForList("select distinct predicate from memory_fact where crate_id = ? and predicate is not"
          + " null", String.class, crateId));
      return null;
    });
  }

  /**
   * Stores what was said under {@code wording} under {@code target} from now on, after the two were found to mean the
   * same. Current facts are placed again in time order.
   *
   * @param inverse the wording reads from the object to the subject; facts without a linked object then stay as they are
   */
  void rewrite(UUID crateId, String wording, String target, boolean inverse) {
    entities.locked(crateId, () -> {
      var current = new ArrayList<Row>();
      for (var row : jdbc.queryForList("select id, entity_id, object_entity_id, fact_value, normalized, status, time_hint,"
          + " valid_from from memory_fact where crate_id = ? and coalesce(field, predicate) = ? order by valid_from,"
          + " created_at", crateId, wording)) {
        UUID id = (UUID) row.get("id"), entity = (UUID) row.get("entity_id"), object = (UUID) row.get("object_entity_id");
        String value = (String) row.get("fact_value"), normalized = (String) row.get("normalized");
        if (inverse) {
          if (entity == null || object == null) continue;
          value = jdbc.queryForObject("select name from memory_entity where id = ?", String.class, entity);
          normalized = GraphModel.normalize(value);
          UUID turned = entity;
          entity = object;
          object = turned;
        }
        boolean isField = entity != null ? hasField(crateId, entity, target) : predicates.isField(crateId, target);
        String field = isField ? target : null, predicate = isField ? null : target;
        jdbc.update("update memory_fact set entity_id = ?, object_entity_id = ?, fact_value = ?, normalized = ?, field = ?,"
            + " predicate = ? where id = ?", entity, object, value, normalized, field, predicate, id);
        if (entity != null && "current".equals(row.get("status"))) {
          jdbc.update("update memory_fact set status = 'waiting' where id = ?", id);
          current.add(new Row(id, crateId, entity, field, predicate, object, normalized, (String) row.get("time_hint"),
              instant(row.get("valid_from"))));
        }
      }
      current.forEach(this::place);
      return null;
    });
  }

  /** Moves the facts stored under wordings that have just become aliases. */
  void adopt(UUID crateId, List<String> wordings) {
    for (String wording : wordings)
      predicates.alias(crateId, wording).ifPresent(alias -> rewrite(crateId, wording, alias.key(), alias.inverse()));
  }

  /** The user's answer: the two wordings mean the same, the same the other way round, or not. */
  public void answerPredicate(UUID crateId, UUID questionId, String answer) {
    boolean inverse = "inverse".equals(answer);
    if (!inverse && !"same".equals(answer) && !"different".equals(answer))
      throw new IllegalArgumentException("The answer must be same, inverse or different");
    entities.locked(crateId, () -> {
      var question = predicates.close(crateId, questionId);
      if (question == null || "different".equals(answer)) return null;
      predicates.addAlias(crateId, question.key(), question.candidate(), inverse, question.wording());
      adopt(crateId, List.of(question.key()));
      return null;
    });
  }

  /** A person says that {@code wording} means {@code target}. */
  public void mergePredicates(UUID crateId, String wording, String target, boolean inverse) {
    String from = MemoryStructureService.fieldKey(wording), to = MemoryStructureService.fieldKey(target);
    entities.locked(crateId, () -> {
      var targets = predicates.targets(crateId);
      if (!targets.containsKey(to)) throw new NoSuchElementException("No predicate " + target + " exists in this crate.");
      if (from.isEmpty() || from.equals(to)) throw new IllegalArgumentException("Choose two different predicates");
      if (predicates.isField(crateId, from)) throw new IllegalArgumentException("A field cannot be merged into another");
      if (!targets.containsKey(from)) throw new NoSuchElementException("No predicate " + wording + " exists in this crate.");
      predicates.addAlias(crateId, from, to, inverse, PredicateResolutionService.words(from));
      adopt(crateId, List.of(from));
      return null;
    });
  }

  /** New facts with this wording count as their own predicate again; stored ones stay where they are. */
  public void removePredicateAlias(UUID crateId, String alias) {
    entities.locked(crateId, () -> {
      predicates.removeAlias(crateId, MemoryStructureService.fieldKey(alias));
      return null;
    });
  }

  private boolean hasField(UUID crateId, UUID entity, String field) {
    var types = jdbc.queryForList("select type from memory_entity where id = ?", String.class, entity);
    return !types.isEmpty() && structure.fields(crateId, types.getFirst()).stream().anyMatch(f -> f.field().equals(field));
  }

  private String policy(UUID crateId, UUID entity, String field) {
    var type = jdbc.queryForObject("select type from memory_entity where id = ?", String.class, entity);
    return structure.fields(crateId, type).stream().filter(f -> f.field().equals(field))
        .map(MemoryStructureService.Field::policy).findFirst().orElse("replace");
  }

  /** Gives a new fact its status and applies what it does to the stored ones. Runs under the crate lock. */
  private void place(Row fact) {
    if ("ended".equals(fact.time()) && (fact.field() != null || fact.predicate() != null)) {
      end(fact);
      return;
    }
    boolean past = "past".equals(fact.time());
    var same = same(fact, past);
    if (!same.isEmpty()) {
      merge(fact.id(), same.getFirst());
      return;
    }
    if (past) {
      jdbc.update("update memory_fact set status = 'outdated', valid_from = null, valid_to = ? where id = ?",
          Timestamp.from(fact.at()), fact.id());
      return;
    }
    if (fact.field() == null) {
      // A relation holds beside the others; only loose sentences are compared later.
      jdbc.update("update memory_fact set status = 'current', compared = ? where id = ?", fact.predicate() != null, fact.id());
      return;
    }
    var others = jdbc.queryForList("select id, valid_from, confirmed from memory_fact where crate_id = ? and entity_id = ? and"
        + " field = ? and id <> ? and status in ('current','disputed')", fact.crateId(), fact.entityId(), fact.field(),
        fact.id());
    var newer = others.stream().filter(o -> instant(o.get("valid_from")).isAfter(fact.at())).findFirst();
    boolean confirmed = Boolean.TRUE.equals(
        jdbc.queryForObject("select confirmed from memory_fact where id = ?", Boolean.class, fact.id()));
    if (newer.isPresent() && !confirmed) {
      // Arrived late, for example after a retry: it is history already.
      jdbc.update("update memory_fact set status = 'outdated', valid_to = ?, replaced_by = ? where id = ?",
          newer.get().get("valid_from"), newer.get().get("id"), fact.id());
      return;
    }
    jdbc.update("update memory_fact set status = 'current' where id = ?", fact.id());
    if (others.isEmpty()) return;
    boolean flag = "flag".equals(policy(fact.crateId(), fact.entityId(), fact.field()));
    for (var other : others) {
      UUID id = (UUID) other.get("id");
      // What a person confirmed is never replaced without asking, and a rewording must not let it replace silently.
      if (flag || confirmed || Boolean.TRUE.equals(other.get("confirmed"))) openConflict(fact.crateId(), id, fact.id());
      else outdate(id, fact.id(), fact.at());
    }
  }

  /** The stored facts that say the same: the same field or predicate, and the same record or else the same text. */
  private List<UUID> same(Row fact, boolean past) {
    var arguments = new ArrayList<Object>(List.of(fact.crateId(), fact.entityId(), fact.id(),
        fact.field() == null ? "" : fact.field(), fact.predicate() == null ? "" : fact.predicate()));
    String object = "normalized = ?";
    if (fact.objectId() != null) {
      object = "(object_entity_id = ? or object_entity_id is null and normalized = ?)";
      arguments.add(fact.objectId());
    }
    arguments.add(fact.normalized());
    return jdbc.queryForList("select id from memory_fact where crate_id = ? and entity_id = ? and id <> ? and"
        + " coalesce(field, '') = ? and coalesce(predicate, '') = ? and " + object + " and status "
        + (past ? "not in ('ended','corrected','waiting')" : "in ('current','disputed')"), UUID.class, arguments.toArray());
  }

  /** "I left Corvus": closes the matching value; the marker row keeps the source, so that forgetting it reopens. */
  private void end(Row fact) {
    String field = fact.field() == null ? "" : fact.field(), predicate = fact.predicate() == null ? "" : fact.predicate();
    var open = jdbc.queryForList("select id, normalized, object_entity_id, confirmed from memory_fact where crate_id = ? and"
        + " entity_id = ? and coalesce(field, '') = ? and coalesce(predicate, '') = ? and id <> ? and status in"
        + " ('current','disputed')", fact.crateId(), fact.entityId(), field, predicate, fact.id());
    var matching = open.stream().filter(o -> fact.normalized().isEmpty() || fact.normalized().equals(o.get("normalized"))
        || fact.objectId() != null && fact.objectId().equals(o.get("object_entity_id"))).toList();
    if (matching.isEmpty()) {
      if (fact.normalized().isEmpty()) jdbc.update("delete from memory_fact where id = ?", fact.id());
      else jdbc.update("update memory_fact set status = 'outdated', valid_from = null, valid_to = ? where id = ?",
          Timestamp.from(fact.at()), fact.id());
      return;
    }
    var confirmed = matching.stream().filter(o -> Boolean.TRUE.equals(o.get("confirmed"))).toList();
    if (!confirmed.isEmpty()) {
      // "It ended" against a confirmed value is a question; a repeated statement does not ask again.
      var asked = jdbc.queryForList("select id from memory_fact where crate_id = ? and entity_id = ? and"
          + " coalesce(field, '') = ? and coalesce(predicate, '') = ? and id <> ? and time_hint = 'ended' and status ="
          + " 'disputed' and normalized = ?", UUID.class, fact.crateId(), fact.entityId(), field, predicate, fact.id(),
          fact.normalized());
      if (!asked.isEmpty()) merge(fact.id(), asked.getFirst());
      else confirmed.forEach(o -> openConflict(fact.crateId(), (UUID) o.get("id"), fact.id()));
      return;
    }
    jdbc.update("update memory_fact set status = 'ended' where id = ?", fact.id());
    for (var other : matching) outdate((UUID) other.get("id"), fact.id(), fact.at());
  }

  /** The fact is history; open conflicts about it are settled by that. */
  void outdate(UUID factId, UUID replacedBy, Instant at) {
    // A rejected "it ended" statement closes nothing and is no history of its own.
    if (jdbc.update("update memory_fact set status = 'ended' where id = ? and time_hint = 'ended'", factId) == 0)
      jdbc.update("update memory_fact set status = 'outdated', valid_to = ?, replaced_by = ? where id = ?",
          Timestamp.from(at), replacedBy, factId);
    for (var row : jdbc.queryForList("select id, fact_a, fact_b from memory_fact_conflict where status = 'open' and"
        + " (fact_a = ? or fact_b = ?)", factId, factId)) {
      jdbc.update("update memory_fact_conflict set status = 'resolved' where id = ?", row.get("id"));
      settle(factId.equals(row.get("fact_a")) ? (UUID) row.get("fact_b") : (UUID) row.get("fact_a"));
    }
  }

  /** A disputed fact without an open conflict is current again. */
  private void settle(UUID factId) {
    // An "it ended" statement that is no longer disputed was accepted as true by neither side.
    jdbc.update("update memory_fact set status = 'ended' where id = ? and status = 'disputed' and time_hint = 'ended'", factId);
    jdbc.update("update memory_fact set status = 'current' where id = ? and status = 'disputed' and not exists (select 1"
        + " from memory_fact_conflict c where c.status = 'open' and (c.fact_a = memory_fact.id or c.fact_b = memory_fact.id))",
        factId);
  }

  void openConflict(UUID crateId, UUID one, UUID two) {
    boolean ordered = one.toString().compareTo(two.toString()) < 0;
    UUID a = ordered ? one : two, b = ordered ? two : one;
    if (jdbc.queryForObject("select count(*) from memory_fact_conflict where fact_a = ? and fact_b = ?", Long.class, a, b) > 0)
      return;
    jdbc.update("insert into memory_fact_conflict (id, crate_id, fact_a, fact_b, status, created_at) values (?,?,?,?,'open',?)",
        UUID.randomUUID(), crateId, a, b, Timestamp.from(Instant.now()));
    jdbc.update("update memory_fact set status = 'disputed' where id in (?, ?)", a, b);
  }

  /** Moves the sources of a repeated fact to the stored one. */
  void merge(UUID repeated, UUID stored) {
    UUID crateId = jdbc.queryForObject("select crate_id from memory_fact where id = ?", UUID.class, stored);
    for (UUID entry : jdbc.queryForList("select entry_id from memory_fact_source where fact_id = ?", UUID.class, repeated))
      addSource(crateId, stored, entry);
    // What the repetition knew beyond the stored fact stays.
    var more = jdbc.queryForMap("select object_entity_id, object_mention_id, confirmed from memory_fact where id = ?", repeated);
    jdbc.update("update memory_fact set object_mention_id = case when object_entity_id is null and object_mention_id is null"
        + " then ? else object_mention_id end where id = ?", more.get("object_mention_id"), stored);
    jdbc.update("update memory_fact set object_entity_id = coalesce(object_entity_id, ?) where id = ?",
        more.get("object_entity_id"), stored);
    if (Boolean.TRUE.equals(more.get("confirmed")))
      jdbc.update("update memory_fact set confirmed = true where id = ?", stored);
    jdbc.update("update memory_fact set replaced_by = ? where replaced_by = ?", stored, repeated);
    jdbc.update("delete from memory_fact where id = ?", repeated);
  }

  private void addSource(UUID crateId, UUID factId, UUID entryId) {
    if (jdbc.queryForObject("select count(*) from memory_fact_source where fact_id = ? and entry_id = ?", Long.class,
        factId, entryId) == 0)
      jdbc.update("insert into memory_fact_source (fact_id, entry_id, crate_id) values (?,?,?)", factId, entryId, crateId);
  }

  UUID user(UUID crateId) {
    UUID id = userId(crateId);
    if (jdbc.queryForObject("select count(*) from memory_entity where id = ?", Long.class, id) == 0)
      jdbc.update("insert into memory_entity (id, crate_id, name, type, created_at, manual) values (?,?,'user','USER',?,true)", id,
          crateId, Timestamp.from(Instant.now()));
    return id;
  }

  // ---- answers and deletion --------------------------------------------------------------------

  /** The user's answer: one of the two facts holds, or both do. Answering a resolved conflict changes nothing. */
  public Conflict resolve(UUID crateId, UUID conflictId, UUID currentFactId, boolean bothTrue) {
    if ((currentFactId == null) != bothTrue)
      throw new IllegalArgumentException("Give either the id of the fact that holds or bothTrue, not both");
    return entities.locked(crateId, () -> {
      var rows = jdbc.queryForList("select * from memory_fact_conflict where id = ? and crate_id = ?", conflictId, crateId);
      if (rows.isEmpty()) throw new NoSuchElementException("No conflict " + conflictId + " exists in this crate.");
      var row = rows.getFirst();
      UUID a = (UUID) row.get("fact_a"), b = (UUID) row.get("fact_b");
      if (!bothTrue && !a.equals(currentFactId) && !b.equals(currentFactId))
        throw new IllegalArgumentException("That fact is not part of this conflict");
      if ("open".equals(row.get("status"))) {
        jdbc.update("update memory_fact_conflict set status = 'resolved' where id = ?", conflictId);
        if (bothTrue) {
          settle(a);
          settle(b);
        } else {
          UUID other = a.equals(currentFactId) ? b : a;
          boolean ended = jdbc.queryForObject("select count(*) from memory_fact where id = ? and time_hint = 'ended'",
              Long.class, currentFactId) > 0;
          outdate(other, currentFactId, Instant.now());
          if (ended) jdbc.update("update memory_fact set status = 'ended' where id = ?", currentFactId);
          else settle(currentFactId);
        }
      }
      return conflict(crateId, conflictId);
    });
  }

  /** After an entry was deleted: drops facts it alone supported and brings back what they had replaced. */
  public void prune(UUID crateId) {
    entities.locked(crateId, () -> {
      for (var row : jdbc.queryForList("select id, replaced_by from memory_fact f where crate_id = ? and not exists"
          + " (select 1 from memory_fact_source s where s.fact_id = f.id) and manual = false", crateId)) {
        UUID id = (UUID) row.get("id");
        var successor = jdbc.queryForList("select replaced_by from memory_fact where id = ?", UUID.class, id);
        UUID next = successor.isEmpty() ? null : successor.getFirst();
        if (next == null)
          jdbc.update("update memory_fact set status = 'current', valid_to = null, replaced_by = null where replaced_by = ?"
              + " and status = 'outdated'", id);
        else jdbc.update("update memory_fact set replaced_by = ? where replaced_by = ?", next, id);
        var partners = jdbc.queryForList("select case when fact_a = ? then fact_b else fact_a end from memory_fact_conflict"
            + " where fact_a = ? or fact_b = ?", UUID.class, id, id, id);
        jdbc.update("delete from memory_fact where id = ?", id);
        partners.forEach(this::settle);
      }
      return null;
    });
  }

  // ---- read ------------------------------------------------------------------------------------

  private static final String FACTS = "select f.*, e.name as subject, o.name as object_name from memory_fact f left join"
      + " memory_entity e on e.id = f.entity_id left join memory_entity o on o.id = f.object_entity_id where f.crate_id = ?";

  private List<Fact> facts(UUID crateId, String where, Object... arguments) {
    var all = new ArrayList<Object>();
    all.add(crateId);
    all.addAll(List.of(arguments));
    return jdbc.queryForList(FACTS + where + " order by f.created_at, f.id", all.toArray()).stream()
        .map(row -> new Fact((UUID) row.get("id"), (UUID) row.get("entity_id"), (String) row.get("subject"),
            (String) row.get("field"), (String) row.get("fact_value"), (String) row.get("statement"),
            (String) row.get("status"), instant(row.get("valid_from")), instant(row.get("valid_to")),
            (UUID) row.get("replaced_by"),
            jdbc.queryForList("select entry_id from memory_fact_source where fact_id = ?", UUID.class, row.get("id")),
            (Boolean) row.get("confirmed"), (Boolean) row.get("manual"), (String) row.get("edited_by"),
            (String) row.get("predicate"), (UUID) row.get("object_entity_id"), (String) row.get("object_name")))
        .toList();
  }

  private Fact fact(UUID crateId, UUID id) {
    var found = facts(crateId, " and f.id = ?", id);
    return found.isEmpty() ? null : found.getFirst();
  }

  /** Every fact of an entity, current and past. */
  public List<Fact> factsOf(UUID crateId, UUID entityId) {
    return facts(crateId, " and f.entity_id = ? and f.status <> 'ended'", entityId);
  }

  /** What other records' facts say about this one. */
  public List<Fact> pointingTo(UUID crateId, UUID entityId) {
    return facts(crateId, " and f.object_entity_id = ? and f.status in ('current','disputed')", entityId);
  }

  /** Every placed fact of a crate, grouped by the order of entry. */
  public List<Fact> all(UUID crateId) {
    return facts(crateId, " and f.status not in ('ended','waiting')");
  }

  /** The entities a name can mean; a blank name or "user" means the human user. */
  public List<UUID> subjects(UUID crateId, String name) {
    if (isSelf(name)) return List.of(userId(crateId));
    return jdbc.queryForList("select distinct entity_id from memory_entity_alias where crate_id = ? and normalized_alias = ?",
        UUID.class, crateId, EntityNames.normalize(name));
  }

  private Conflict conflict(UUID crateId, UUID id) {
    var row = jdbc.queryForMap("select * from memory_fact_conflict where id = ?", id);
    return new Conflict(id, (String) row.get("status"), fact(crateId, (UUID) row.get("fact_a")),
        fact(crateId, (UUID) row.get("fact_b")));
  }

  public List<Conflict> openConflicts(UUID crateId) {
    return jdbc.queryForList("select id from memory_fact_conflict where crate_id = ? and status = 'open' order by"
        + " created_at, id", UUID.class, crateId).stream().map(id -> conflict(crateId, id)).toList();
  }

  /** The open conflicts about anything these entries are about, the user included. */
  public List<Conflict> conflictsFor(UUID crateId, List<UUID> entryIds) {
    var involved = involved(crateId, entryIds);
    return openConflicts(crateId).stream().filter(c -> involved.contains(c.first().entityId())).toList();
  }

  private Set<UUID> involved(UUID crateId, List<UUID> entryIds) {
    var involved = new LinkedHashSet<UUID>();
    involved.add(userId(crateId));
    for (UUID entry : entryIds) {
      involved.addAll(jdbc.queryForList("select entity_id from memory_entity_mention where entry_id = ? and crate_id = ?"
          + " and entity_id is not null", UUID.class, entry, crateId));
    }
    return involved;
  }

  /**
   * The facts to show with recalled entries: open conflicts, then the records the query asks about, the user, the
   * records of the entries and the other names on record.
   *
   * @param query what the agent looks for, or null
   * @param maxTokens the most the block and notes may cost, or a negative number for no limit
   * @param cost the token cost of a text
   */
  public Knowledge knowledge(UUID crateId, List<UUID> entryIds, String query, int maxTokens, ToIntFunction<String> cost) {
    if (!active(crateId)) return Knowledge.NONE;
    var found = finder.find(crateId, query);
    var order = new LinkedHashSet<UUID>(found.named());
    order.addAll(found.possible());
    order.addAll(involved(crateId, entryIds));
    var facts = new ArrayList<Fact>();
    for (UUID entity : order) facts.addAll(factsOf(crateId, entity));
    var conflicts = openConflicts(crateId).stream().filter(c -> order.contains(c.first().entityId())).toList();
    var policies = new java.util.HashMap<String, String>();
    structure.types(crateId)
        .forEach(t -> t.fields().forEach(f -> policies.put(t.type() + "." + f.field(), f.policy())));

    // Connections lead away from what was asked about, or else from the user and what the entries are about.
    var configured = settings.current(crateId);
    var paths = new ArrayList<MemoryGraphService.Path>();
    if (configured.isRelationsEnabled()) {
      var starts = new LinkedHashSet<UUID>(found.named());
      starts.addAll(found.possible());
      if (starts.isEmpty()) starts.addAll(involved(crateId, entryIds));
      int length = 0;
      for (var path : graph.paths(crateId, starts, configured.getHopDepth())) {
        if (paths.size() == configured.getMaxPaths()) break;
        if (length + path.line().length() > MAX_BLOCK_CHARACTERS) continue;
        paths.add(path);
        length += path.line().length();
      }
    }
    var connected = paths.stream().flatMap(p -> p.facts().stream()).collect(java.util.stream.Collectors.toSet());

    List<String> lines = new ArrayList<>();
    // A fact a path shows is listed only when that path does not fit.
    var covered = new LinkedHashMap<UUID, String>();
    for (var conflict : conflicts) lines.add("- OPEN CONFLICT " + describe(conflict));
    for (UUID entity : order) {
      var rows = jdbc.queryForList("select name, type from memory_entity where id = ?", entity);
      if (rows.isEmpty()) continue;
      String name = (String) rows.getFirst().get("name"), type = (String) rows.getFirst().get("type");
      String prefix = found.possible().contains(entity) ? "- possibly relevant, " : "- ";
      boolean any = false;
      for (var fact : facts) {
        if (!entity.equals(fact.entityId()) || !"current".equals(fact.status())) continue;
        String line = prefix + name + ": " + (fact.relation() == null ? fact.statement()
            : fact.relation() + " " + fact.object());
        boolean more = false;
        if ("keep".equals(policies.get(type + "." + fact.field()))) {
          var formerly = facts.stream().filter(o -> "outdated".equals(o.status()) && Objects.equals(o.field(), fact.field())
              && Objects.equals(o.entityId(), fact.entityId())).map(Fact::value).distinct().toList();
          if (!formerly.isEmpty()) {
            line += " (formerly " + String.join(", ", formerly) + ")";
            more = true;
          }
        }
        if (!more && connected.contains(fact.id())) covered.put(fact.id(), line);
        else lines.add(line);
        any = true;
      }
      if (!any && found.named().contains(entity)) lines.add(prefix + name + " (" + type.toLowerCase(Locale.ROOT) + "): no current facts");
    }
    var shown = new LinkedHashSet<UUID>(order);
    paths.forEach(p -> shown.addAll(p.records()));
    var known = finder.knownNames(crateId, shown);
    String others = known.isEmpty() ? null : "Other names on record (ask with memory_facts): " + String.join(", ", known);

    var budget = new Budget(maxTokens, cost);
    StringBuilder block = new StringBuilder();
    budget.add(block, lines, MAX_BLOCK_CHARACTERS);
    var connections = new ArrayList<Connection>();
    StringBuilder walked = new StringBuilder();
    for (var path : paths) {
      String line = (found.possible().contains(path.start()) ? "- possibly relevant, " : "- ") + path.line();
      if (!budget.add(walked, line)) continue;
      connections.add(new Connection(path.line(), path.sources()));
      path.facts().forEach(covered::remove);
    }
    budget.add(block, new ArrayList<>(covered.values()), MAX_BLOCK_CHARACTERS);
    if (walked.length() > 0) block.append("Known connections:\n").append(walked);
    if (others != null) budget.add(block, List.of(others), MAX_BLOCK_CHARACTERS);
    int used = budget.used;

    Map<UUID, String> notes = new LinkedHashMap<>();
    for (UUID entry : entryIds) {
      var parts = new ArrayList<String>();
      for (var fact : facts) {
        if (!fact.sources().contains(entry)) continue;
        if ("disputed".equals(fact.status())) parts.add("disputed: " + fact.statement());
        else if ("corrected".equals(fact.status())) parts.add(corrected(crateId, fact));
        // Facts that were stated as past have no start: the entry was right about them.
        else if ("outdated".equals(fact.status()) && fact.validFrom() != null) parts.add(outdated(crateId, fact));
      }
      if (parts.isEmpty()) continue;
      String note = String.join("; ", parts);
      int tokens = maxTokens < 0 ? 0 : cost.applyAsInt(note);
      if (maxTokens >= 0 && used + tokens > maxTokens) continue;
      notes.put(entry, note);
      used += tokens;
    }
    return new Knowledge(block.toString(), notes, conflicts, used, !found.named().isEmpty(), connections);
  }

  /** What is left of the token share; a line that does not fit is skipped. */
  private static final class Budget {
    private final int maxTokens;
    private final ToIntFunction<String> cost;
    private int used, characters;

    Budget(int maxTokens, ToIntFunction<String> cost) {
      this.maxTokens = maxTokens;
      this.cost = cost;
    }

    /** @return false when the tokens are spent */
    boolean add(StringBuilder to, String line) {
      int tokens = maxTokens < 0 ? 0 : cost.applyAsInt(line);
      if (maxTokens >= 0 && used + tokens > maxTokens) return false;
      to.append(line).append('\n');
      used += tokens;
      return true;
    }

    /** Lines of the list of facts, which also has a length limit of its own. */
    void add(StringBuilder to, List<String> lines, int maxCharacters) {
      for (String line : lines)
        if (characters + line.length() <= maxCharacters && add(to, line)) characters += line.length();
    }
  }

  private String corrected(UUID crateId, Fact fact) {
    Fact now = fact.replacedBy() == null ? null : fact(crateId, fact.replacedBy());
    return "corrected: \"" + fact.statement() + "\" was wrong"
        + (now == null ? "" : ", right is \"" + now.statement() + "\"");
  }

  private String outdated(UUID crateId, Fact fact) {
    Fact now = fact.replacedBy() == null ? null : fact(crateId, fact.replacedBy());
    String since = fact.validTo() == null ? "" : " (since " + fact.validTo().toString().substring(0, 10) + ")";
    if (now == null || "ended".equals(now.status())) return "outdated: \"" + fact.statement() + "\" no longer holds" + since;
    return "outdated: " + (now.field() == null ? "now \"" + now.statement() + "\""
        : now.field().replace('_', ' ') + " is now " + now.value()) + since;
  }

  /** One conflict with the ids an answer needs. */
  public static String describe(Conflict conflict) {
    return "(conflictId " + conflict.id() + ") about " + conflict.first().subject() + ": \"" + conflict.first().statement()
        + "\" (factId " + conflict.first().id() + ") or \"" + conflict.second().statement() + "\" (factId "
        + conflict.second().id() + ")";
  }

  /** True when the crate holds any record; the token window then keeps room for what recall says about them. */
  public boolean any(UUID crateId) {
    return active(crateId)
        && jdbc.queryForObject("select count(*) from memory_entity where crate_id = ?", Long.class, crateId) > 0;
  }

  // ---- edits by a person -----------------------------------------------------------------------

  /** A fact typed by hand: it is confirmed, needs no entry, and replaces what the field held. */
  UUID add(UUID crateId, UUID entityId, String field, String value, String statement, String actor) {
    return entities.locked(crateId, () -> {
      requireRecord(crateId, entityId);
      return addLocked(crateId, entityId, field, "", null, value, statement, actor);
    });
  }

  /** A connection typed by hand, from one record to another. */
  UUID connect(UUID crateId, UUID entityId, String predicate, UUID objectId, String statement, String actor) {
    return entities.locked(crateId, () -> {
      requireRecord(crateId, entityId);
      requireRecord(crateId, objectId);
      if (entityId.equals(objectId)) throw new IllegalArgumentException("A record cannot be connected to itself");
      String key = MemoryStructureService.fieldKey(predicate);
      if (key.isEmpty()) throw new IllegalArgumentException("A relation is required");
      UUID subject = entityId, object = objectId;
      var alias = predicates.alias(crateId, key);
      if (alias.isPresent()) {
        key = alias.get().key();
        if (alias.get().inverse()) {
          subject = objectId;
          object = entityId;
        }
      }
      boolean field = hasField(crateId, subject, key);
      if (!field) predicates.register(crateId, predicate);
      String value = jdbc.queryForObject("select name from memory_entity where id = ?", String.class, object);
      return addLocked(crateId, subject, field ? key : "", field ? "" : key, object, value, statement, actor);
    });
  }

  private void requireRecord(UUID crateId, UUID entityId) {
    if (jdbc.queryForObject("select count(*) from memory_entity where id = ? and crate_id = ?", Long.class, entityId,
        crateId) == 0)
      throw new NoSuchElementException("No record " + entityId + " exists in this crate.");
  }

  private UUID addLocked(UUID crateId, UUID entityId, String field, String predicate, UUID objectId, String value,
      String statement, String actor) {
    String key = MemoryStructureService.fieldKey(field), relation = MemoryStructureService.fieldKey(predicate);
    String clean = clip(value, MAX_VALUE), sentence = clip(statement, MAX_STATEMENT);
    if (!key.isEmpty() && !hasField(crateId, entityId, key)) throw new IllegalArgumentException("This type has no field " + field);
    if ((!key.isEmpty() || !relation.isEmpty()) && clean.isEmpty()) throw new IllegalArgumentException("A value is required");
    if (!key.isEmpty() && sentence.isEmpty()) sentence = PredicateResolutionService.words(key) + ": " + clean;
    if (!relation.isEmpty() && sentence.isEmpty())
      sentence = jdbc.queryForObject("select name from memory_entity where id = ?", String.class, entityId) + " "
          + PredicateResolutionService.words(relation) + " " + clean;
    if (sentence.isEmpty()) throw new IllegalArgumentException("A statement is required");
    boolean connects = !key.isEmpty() || !relation.isEmpty();
    UUID object = objectId;
    if (object == null && connects && relations(crateId)) object = recordNamed(crateId, entityId, clean);
    UUID id = UUID.randomUUID();
    Instant now = Instant.now();
    jdbc.update("insert into memory_fact (id, crate_id, entity_id, field, predicate, object_entity_id, fact_value, statement,"
        + " normalized, status, time_hint, valid_from, compared, confirmed, manual, edited_by, created_at)"
        + " values (?,?,?,?,?,?,?,?,?,'current','current',?,true,true,true,?,?)", id, crateId, entityId,
        key.isEmpty() ? null : key, relation.isEmpty() ? null : relation, object, clean.isEmpty() ? null : clean, sentence,
        GraphModel.normalize(connects ? clean : sentence), Timestamp.from(now), actor, Timestamp.from(now));
    if (!key.isEmpty())
      for (UUID other : jdbc.queryForList("select id from memory_fact where crate_id = ? and entity_id = ? and field = ?"
          + " and id <> ? and status in ('current','disputed')", UUID.class, crateId, entityId, key, id))
        outdate(other, id, now);
    return id;
  }

  /** The fact an edit is about, refused when it changed since the editor saw it. */
  private Fact editable(UUID crateId, UUID factId, String version) {
    Fact fact = fact(crateId, factId);
    if (fact == null) throw new NoSuchElementException("No fact " + factId + " exists in this crate.");
    if (!fact.version().equals(version))
      throw new IllegalStateException("This fact changed in the meantime. Reload the record and try again.");
    return fact;
  }

  void confirm(UUID crateId, UUID factId, String version, String actor) {
    entities.locked(crateId, () -> {
      var fact = editable(crateId, factId, version);
      if (!"current".equals(fact.status()) && !"disputed".equals(fact.status()))
        throw new IllegalStateException("Only a current or disputed fact can be confirmed");
      // Confirming one side of a conflict answers it.
      for (var row : jdbc.queryForList("select id, fact_a, fact_b from memory_fact_conflict where status = 'open' and"
          + " (fact_a = ? or fact_b = ?)", factId, factId)) {
        jdbc.update("update memory_fact_conflict set status = 'resolved' where id = ?", row.get("id"));
        outdate(factId.equals(row.get("fact_a")) ? (UUID) row.get("fact_b") : (UUID) row.get("fact_a"), factId, Instant.now());
      }
      settle(factId);
      jdbc.update("update memory_fact set confirmed = true, edited_by = ? where id = ?", actor, factId);
      return null;
    });
  }

  /** The stored value was never true: it is kept as corrected and hidden, and the given one takes its place. */
  UUID correct(UUID crateId, UUID factId, String version, String value, String statement, String actor) {
    return entities.locked(crateId, () -> {
      var fact = editable(crateId, factId, version);
      var open = jdbc.queryForList("select case when fact_a = ? then fact_b else fact_a end from memory_fact_conflict"
          + " where status = 'open' and (fact_a = ? or fact_b = ?)", UUID.class, factId, factId, factId);
      jdbc.update("delete from memory_fact_conflict where status = 'open' and (fact_a = ? or fact_b = ?)", factId, factId);
      jdbc.update("update memory_fact set status = 'corrected', edited_by = ? where id = ?", actor, factId);
      UUID id = addLocked(crateId, fact.entityId(), fact.field(), fact.predicate(), null, value, statement, actor);
      jdbc.update("update memory_fact set replaced_by = ?, valid_to = ? where id = ?", id, Timestamp.from(Instant.now()), factId);
      open.forEach(this::settle);
      return id;
    });
  }

  /** The stored value was true and has ended. */
  void close(UUID crateId, UUID factId, String version, String actor) {
    entities.locked(crateId, () -> {
      var fact = editable(crateId, factId, version);
      if (!"current".equals(fact.status()) && !"disputed".equals(fact.status()))
        throw new IllegalStateException("This fact is already history");
      outdate(factId, null, Instant.now());
      jdbc.update("update memory_fact set edited_by = ? where id = ?", actor, factId);
      return null;
    });
  }

  void delete(UUID crateId, UUID factId, String version) {
    entities.locked(crateId, () -> {
      editable(crateId, factId, version);
      var partners = jdbc.queryForList("select case when fact_a = ? then fact_b else fact_a end from memory_fact_conflict"
          + " where fact_a = ? or fact_b = ?", UUID.class, factId, factId, factId);
      jdbc.update("update memory_fact set replaced_by = null where replaced_by = ?", factId);
      jdbc.update("delete from memory_fact where id = ?", factId);
      partners.forEach(this::settle);
      return null;
    });
  }

  // ---- backup ----------------------------------------------------------------------------------

  private static final String[] EXPORT = {"memory_entity_type", "memory_type_field", "memory_fact", "memory_fact_source",
      "memory_fact_conflict", "memory_predicate", "memory_predicate_alias", "memory_predicate_question"};

  public Map<String, List<Map<String, Object>>> export(UUID crateId) {
    var result = new LinkedHashMap<String, List<Map<String, Object>>>();
    for (String table : EXPORT)
      result.put(table, jdbc.queryForList("select * from " + table + " where crate_id = ?", crateId).stream().map(row -> {
        Map<String, Object> value = new LinkedHashMap<>();
        row.forEach((key, column) -> {
          Object plain = column instanceof java.time.OffsetDateTime time ? time.toInstant().toString()
              : column instanceof Timestamp time ? time.toInstant().toString()
              : column == null || column instanceof Number || column instanceof Boolean ? column : column.toString();
          value.put(key.toLowerCase(Locale.ROOT), plain);
        });
        return value;
      }).toList());
    // Which open name a fact waits for, so that a restore can find it again.
    var names = new java.util.HashMap<String, String>();
    jdbc.query("select id, normalized_name from memory_entity_mention where crate_id = ?",
        rs -> { names.put(rs.getString(1), rs.getString(2)); }, crateId);
    for (var row : result.get("memory_fact")) {
      if (row.get("mention_id") != null) row.put("mention_name", names.get((String) row.get("mention_id")));
      if (row.get("object_mention_id") != null)
        row.put("object_mention_name", names.get((String) row.get("object_mention_id")));
    }
    return result;
  }

  /** Restores an export into a new crate; ids change. Mentions of waiting facts are matched by name. */
  public void restore(UUID crateId, Map<String, List<Map<String, Object>>> data, Map<UUID, UUID> entryIds,
      Map<String, UUID> entityIds) {
    var fields = data.getOrDefault("memory_type_field", List.of()).stream()
        .sorted(java.util.Comparator.comparingInt(f -> ((Number) f.get("position")).intValue())).toList();
    var types = data.getOrDefault("memory_entity_type", List.of()).stream()
        .sorted(java.util.Comparator.comparingInt(t -> ((Number) t.get("position")).intValue()))
        .map(t -> new MemoryStructureService.Type((String) t.get("type"), (String) t.get("label"), (String) t.get("hint"),
            fields.stream().filter(f -> f.get("type").equals(t.get("type"))).map(f -> new MemoryStructureService.Field(
                (String) f.get("field"), (String) f.get("label"), (String) f.get("policy"))).toList()))
        .toList();
    if (!types.isEmpty()) structure.write(crateId, types);
    Map<String, UUID> ids = new java.util.HashMap<>();
    var rows = data.getOrDefault("memory_fact", List.of());
    rows.forEach(row -> ids.put((String) row.get("id"), UUID.randomUUID()));
    for (var row : rows) {
      UUID entity = row.get("entity_id") == null ? null : entityIds.get((String) row.get("entity_id"));
      UUID mention = null;
      if (entity == null && "waiting".equals(row.get("status")))
        mention = waitingMention(crateId, data, entryIds, row, (String) row.get("mention_name"));
      UUID object = row.get("object_entity_id") == null ? null : entityIds.get((String) row.get("object_entity_id"));
      UUID objectMention = row.get("object_mention_name") == null ? null
          : waitingMention(crateId, data, entryIds, row, (String) row.get("object_mention_name"));
      jdbc.update("insert into memory_fact (id, crate_id, entity_id, mention_id, field, predicate, object_entity_id,"
          + " object_mention_id, wording, fact_value, statement, normalized, status, time_hint, valid_from, valid_to,"
          + " replaced_by, compared, created_at, confirmed, manual, edited_by)"
          + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
          ids.get((String) row.get("id")), crateId, entity, mention, row.get("field"), row.get("predicate"), object,
          objectMention, row.get("wording"), row.get("fact_value"),
          row.get("statement"), row.get("normalized"), row.get("status"), row.get("time_hint"),
          timestamp(row.get("valid_from")), timestamp(row.get("valid_to")),
          row.get("replaced_by") == null ? null : ids.get((String) row.get("replaced_by")), row.get("compared"),
          timestamp(row.get("created_at")), Boolean.TRUE.equals(row.get("confirmed")),
          Boolean.TRUE.equals(row.get("manual")), row.get("edited_by"));
    }
    for (var row : data.getOrDefault("memory_fact_source", List.of())) {
      UUID entry = entryIds.get(UUID.fromString((String) row.get("entry_id")));
      if (entry != null) addSource(crateId, ids.get((String) row.get("fact_id")), entry);
    }
    for (var row : data.getOrDefault("memory_fact_conflict", List.of())) {
      UUID one = ids.get((String) row.get("fact_a")), two = ids.get((String) row.get("fact_b"));
      boolean ordered = one.toString().compareTo(two.toString()) < 0;
      jdbc.update("insert into memory_fact_conflict (id, crate_id, fact_a, fact_b, status, created_at) values (?,?,?,?,?,?)",
          UUID.randomUUID(), crateId, ordered ? one : two, ordered ? two : one, row.get("status"),
          timestamp(row.get("created_at")));
    }
    for (var row : data.getOrDefault("memory_predicate", List.of()))
      jdbc.update("insert into memory_predicate (crate_id, predicate_key, label, created_at) values (?,?,?,?)", crateId,
          row.get("predicate_key"), row.get("label"), timestamp(row.get("created_at")));
    for (var row : data.getOrDefault("memory_predicate_alias", List.of()))
      jdbc.update("insert into memory_predicate_alias (crate_id, alias_key, predicate_key, inverse, wording) values"
          + " (?,?,?,?,?)", crateId, row.get("alias_key"), row.get("predicate_key"), row.get("inverse"), row.get("wording"));
    for (var row : data.getOrDefault("memory_predicate_question", List.of()))
      jdbc.update("insert into memory_predicate_question (id, crate_id, wording_key, wording, candidate_key, example, status,"
          + " created_at) values (?,?,?,?,?,?,?,?)", UUID.randomUUID(), crateId, row.get("wording_key"), row.get("wording"),
          row.get("candidate_key"), row.get("example"), row.get("status"), timestamp(row.get("created_at")));
  }

  /**
   * The restored pending mention of the entry a waiting fact came from.
   *
   * @param name the normalized name it waited for, or null in bundles that do not say
   */
  private UUID waitingMention(UUID crateId, Map<String, List<Map<String, Object>>> data, Map<UUID, UUID> entryIds,
      Map<String, Object> fact, String name) {
    for (var source : data.getOrDefault("memory_fact_source", List.of())) {
      if (!fact.get("id").equals(source.get("fact_id"))) continue;
      UUID entry = entryIds.get(UUID.fromString((String) source.get("entry_id")));
      var arguments = new ArrayList<Object>(List.of(crateId, entry));
      if (name != null) arguments.add(name);
      var found = jdbc.queryForList("select id from memory_entity_mention where crate_id = ? and entry_id = ? and"
          + " status = 'pending'" + (name == null ? "" : " and normalized_name = ?") + " order by created_at, name", UUID.class,
          arguments.toArray());
      if (!found.isEmpty()) return found.getFirst();
    }
    return null;
  }

  private static Timestamp timestamp(Object value) {
    return value == null ? null : Timestamp.from(Instant.parse((String) value));
  }

  static Instant instant(Object value) {
    if (value == null) return null;
    return value instanceof Timestamp time ? time.toInstant() : ((java.time.OffsetDateTime) value).toInstant();
  }

  private static String clip(String value, int max) {
    String text = value == null ? "" : value.strip();
    return text.length() > max ? text.substring(0, max) : text;
  }
}
