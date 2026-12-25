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
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.graph.GraphModel;

/**
 * Facts about entities and what happens when a new one disagrees with a stored one. A fact with a field is handled by
 * that field's policy: {@code replace} moves the old value to history, {@code keep} does the same but keeps showing it,
 * {@code flag} marks both as disputed and asks the user. Loose facts are stored as current and compared later by
 * {@link FactComparisonJob}. The entries themselves are never changed; permissions are checked by {@link MemoryService}.
 */
@Service
public class MemoryFactService {
  private static final Logger log = LoggerFactory.getLogger(MemoryFactService.class);
  static final int MAX_FACTS = 20, MAX_VALUE = 500, MAX_STATEMENT = 1_000, MAX_BLOCK_CHARACTERS = 2_000;
  private static final Set<String> SELF = Set.of("", "user", "the user", "i", "me", "ich", "der user", "nutzer");
  public record Fact(UUID id, UUID entityId, String subject, String field, String value, String statement, String status,
      Instant validFrom, Instant validTo, UUID replacedBy, List<UUID> sources, boolean confirmed, boolean manual,
      String editedBy) {
    /** Changes whenever the fact does, so that an edit of an outdated page can be refused. */
    @com.fasterxml.jackson.annotation.JsonProperty("version")
    public String version() {
      return Integer.toHexString(Objects.hash(status, field, value, statement, confirmed, replacedBy));
    }
  }

  public record Conflict(UUID id, String status, Fact first, Fact second) {}

  /**
   * What recall adds to the entries.
   *
   * @param block the known facts and open conflicts, or empty
   * @param notes per entry what of it no longer holds
   */
  public record Knowledge(String block, Map<UUID, String> notes, List<Conflict> conflicts, int tokens, boolean asked) {
    public static final Knowledge NONE = new Knowledge("", Map.of(), List.of(), 0, false);
  }

  /** One row while it is placed. */
  private record Row(UUID id, UUID crateId, UUID entityId, String field, String normalized, String time, Instant at) {}

  private final JdbcTemplate jdbc;
  private final RagSettingsService settings;
  private final EntityResolutionService entities;
  private final MemoryStructureService structure;
  private final MemoryRecordFinder finder;

  public MemoryFactService(JdbcTemplate jdbc, RagSettingsService settings, EntityResolutionService entities,
      MemoryStructureService structure, MemoryRecordFinder finder) {
    this.structure = structure;
    this.finder = finder;
    this.jdbc = jdbc;
    this.settings = settings;
    this.entities = entities;
  }

  /** True when facts are kept for this crate: switched on, and names are resolved. */
  public boolean active(UUID crateId) {
    var current = settings.current(crateId);
    return current.isMemoryFactsEnabled() && !"off".equals(current.getMemoryEntitySource());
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
      boolean all = entities.locked(crateId, () -> {
        boolean every = complete;
        int count = 0;
        for (var fact : facts) {
          if (count++ == MAX_FACTS) break;
          every &= insert(crateId, entryId, at, fact);
        }
        return every;
      });
      if (all) jdbc.update("update normalized_document set memory_facts_done = true where id = ?", entryId);
    } catch (RuntimeException e) {
      log.warn("Recording memory facts failed: crate={}, entry={}: {}", crateId, entryId, e.toString());
    }
  }

  /** @return false when the subject could not be resolved */
  private boolean insert(UUID crateId, UUID entryId, Instant at, MemoryExtractionService.FactInput input) {
    String field = MemoryStructureService.fieldKey(input.field());
    String value = clip(input.value(), MAX_VALUE);
    String statement = clip(input.statement(), MAX_STATEMENT);
    String time = input.time() == null ? "current" : input.time().strip().toLowerCase(Locale.ROOT);
    if (!"past".equals(time) && !"ended".equals(time)) time = "current";
    UUID entity = null, mention = null;
    if (isSelf(input.subject())) entity = user(crateId);
    else {
      var rows = jdbc.queryForList("select id, entity_id from memory_entity_mention where entry_id = ? and"
          + " normalized_name = ? order by created_at", entryId, EntityNames.normalize(input.subject()));
      if (rows.isEmpty()) return false;
      entity = (UUID) rows.getFirst().get("entity_id");
      if (entity == null) mention = (UUID) rows.getFirst().get("id");
    }
    // A field counts only if the subject's type has it; for a pending name that is checked once it is answered.
    if (field.isEmpty() || entity != null && !hasField(crateId, entity, field) || value.isEmpty() && !"ended".equals(time))
      field = null;
    if (field != null && statement.isEmpty()) statement = field.replace('_', ' ') + ": " + value;
    if (statement.isEmpty()) return true;
    String normalized = GraphModel.normalize(field == null ? statement : value);
    if (normalized.isEmpty() && !"ended".equals(time)) return true;

    UUID id = UUID.randomUUID();
    jdbc.update("insert into memory_fact (id, crate_id, entity_id, mention_id, field, fact_value, statement, normalized,"
        + " status, time_hint, valid_from, compared, created_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?)", id, crateId, entity,
        mention, field, value.isEmpty() ? null : value, statement, normalized, "waiting", time, Timestamp.from(at), true,
        Timestamp.from(Instant.now()));
    addSource(crateId, id, entryId);
    if (entity != null) place(new Row(id, crateId, entity, field, normalized, time, at));
    return true;
  }

  /** Places the facts that waited for a name the user has now answered. */
  public void attachWaiting(UUID crateId) {
    entities.locked(crateId, () -> {
      for (var row : jdbc.queryForList("select f.id, f.field, f.statement, f.normalized, f.time_hint, f.valid_from, m.entity_id as subject"
          + " from memory_fact f join memory_entity_mention m on m.id = f.mention_id where f.crate_id = ? and"
          + " f.status = 'waiting' and m.entity_id is not null order by f.valid_from, f.created_at", crateId)) {
        UUID id = (UUID) row.get("id"), entity = (UUID) row.get("subject");
        String field = (String) row.get("field"), normalized = (String) row.get("normalized");
        if (field != null && !hasField(crateId, entity, field)) {
          field = null;
          normalized = GraphModel.normalize((String) row.get("statement"));
        }
        jdbc.update("update memory_fact set entity_id = ?, mention_id = null, field = ?, normalized = ? where id = ?",
            entity, field, normalized, id);
        place(new Row(id, crateId, entity, field, normalized, (String) row.get("time_hint"), instant(row.get("valid_from"))));
      }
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
    if ("ended".equals(fact.time()) && fact.field() != null) {
      end(fact);
      return;
    }
    boolean past = "past".equals(fact.time());
    var same = jdbc.queryForList("select id from memory_fact where crate_id = ? and entity_id = ? and id <> ? and"
        + " coalesce(field, '') = ? and normalized = ? and status "
        + (past ? "not in ('ended','corrected')" : "in ('current','disputed')"),
        UUID.class, fact.crateId(), fact.entityId(), fact.id(), fact.field() == null ? "" : fact.field(), fact.normalized());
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
      jdbc.update("update memory_fact set status = 'current', compared = false where id = ?", fact.id());
      return;
    }
    var others = jdbc.queryForList("select id, valid_from, confirmed from memory_fact where crate_id = ? and entity_id = ? and"
        + " field = ? and id <> ? and status in ('current','disputed')", fact.crateId(), fact.entityId(), fact.field(),
        fact.id());
    var newer = others.stream().filter(o -> instant(o.get("valid_from")).isAfter(fact.at())).findFirst();
    if (newer.isPresent()) {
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
      // What a person confirmed is never replaced without asking.
      if (flag || Boolean.TRUE.equals(other.get("confirmed"))) openConflict(fact.crateId(), id, fact.id());
      else outdate(id, fact.id(), fact.at());
    }
  }

  /** "I left Corvus": closes the matching value; the marker row keeps the source, so that forgetting it reopens. */
  private void end(Row fact) {
    var open = jdbc.queryForList("select id, normalized, confirmed from memory_fact where crate_id = ? and entity_id = ? and"
        + " field = ? and id <> ? and status in ('current','disputed')", fact.crateId(), fact.entityId(), fact.field(),
        fact.id());
    var matching = open.stream()
        .filter(o -> fact.normalized().isEmpty() || fact.normalized().equals(o.get("normalized"))).toList();
    if (matching.isEmpty()) {
      if (fact.normalized().isEmpty()) jdbc.update("delete from memory_fact where id = ?", fact.id());
      else jdbc.update("update memory_fact set status = 'outdated', valid_from = null, valid_to = ? where id = ?",
          Timestamp.from(fact.at()), fact.id());
      return;
    }
    var confirmed = matching.stream().filter(o -> Boolean.TRUE.equals(o.get("confirmed"))).toList();
    if (!confirmed.isEmpty()) {
      // "It ended" against a confirmed value is a question; a repeated statement does not ask again.
      var asked = jdbc.queryForList("select id from memory_fact where crate_id = ? and entity_id = ? and field = ? and"
          + " id <> ? and time_hint = 'ended' and status = 'disputed' and normalized = ?", UUID.class, fact.crateId(),
          fact.entityId(), fact.field(), fact.id(), fact.normalized());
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

  private static final String FACTS = "select f.*, e.name as subject from memory_fact f left join memory_entity e on"
      + " e.id = f.entity_id where f.crate_id = ?";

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
            (Boolean) row.get("confirmed"), (Boolean) row.get("manual"), (String) row.get("edited_by")))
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

    List<String> lines = new ArrayList<>();
    for (var conflict : conflicts) lines.add("- OPEN CONFLICT " + describe(conflict));
    for (UUID entity : order) {
      var rows = jdbc.queryForList("select name, type from memory_entity where id = ?", entity);
      if (rows.isEmpty()) continue;
      String name = (String) rows.getFirst().get("name"), type = (String) rows.getFirst().get("type");
      String prefix = found.possible().contains(entity) ? "- possibly relevant, " : "- ";
      boolean any = false;
      for (var fact : facts) {
        if (!entity.equals(fact.entityId()) || !"current".equals(fact.status())) continue;
        String line = prefix + name + ": " + (fact.field() == null ? fact.statement()
            : fact.field().replace('_', ' ') + " " + fact.value());
        if ("keep".equals(policies.get(type + "." + fact.field()))) {
          var formerly = facts.stream().filter(o -> "outdated".equals(o.status()) && Objects.equals(o.field(), fact.field())
              && Objects.equals(o.entityId(), fact.entityId())).map(Fact::value).distinct().toList();
          if (!formerly.isEmpty()) line += " (formerly " + String.join(", ", formerly) + ")";
        }
        lines.add(line);
        any = true;
      }
      if (!any && found.named().contains(entity)) lines.add(prefix + name + " (" + type.toLowerCase(Locale.ROOT) + "): no current facts");
    }
    var shown = new LinkedHashSet<UUID>(order);
    var known = finder.knownNames(crateId, shown);
    if (!known.isEmpty()) lines.add("Other names on record (ask with memory_facts): " + String.join(", ", known));

    int used = 0, characters = 0;
    StringBuilder block = new StringBuilder();
    for (String line : lines) {
      int tokens = maxTokens < 0 ? 0 : cost.applyAsInt(line);
      if (characters + line.length() > MAX_BLOCK_CHARACTERS || maxTokens >= 0 && used + tokens > maxTokens) continue;
      block.append(line).append('\n');
      characters += line.length();
      used += tokens;
    }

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
    return new Knowledge(block.toString(), notes, conflicts, used, !found.named().isEmpty());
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
      if (jdbc.queryForObject("select count(*) from memory_entity where id = ? and crate_id = ?", Long.class, entityId,
          crateId) == 0)
        throw new NoSuchElementException("No record " + entityId + " exists in this crate.");
      return addLocked(crateId, entityId, field, value, statement, actor);
    });
  }

  private UUID addLocked(UUID crateId, UUID entityId, String field, String value, String statement, String actor) {
    String key = MemoryStructureService.fieldKey(field);
    String clean = clip(value, MAX_VALUE), sentence = clip(statement, MAX_STATEMENT);
    if (!key.isEmpty() && !hasField(crateId, entityId, key)) throw new IllegalArgumentException("This type has no field " + field);
    if (!key.isEmpty() && clean.isEmpty()) throw new IllegalArgumentException("A value is required");
    if (!key.isEmpty() && sentence.isEmpty()) sentence = key.replace('_', ' ') + ": " + clean;
    if (sentence.isEmpty()) throw new IllegalArgumentException("A statement is required");
    UUID id = UUID.randomUUID();
    Instant now = Instant.now();
    jdbc.update("insert into memory_fact (id, crate_id, entity_id, field, fact_value, statement, normalized, status,"
        + " time_hint, valid_from, compared, confirmed, manual, edited_by, created_at)"
        + " values (?,?,?,?,?,?,?,'current','current',?,true,true,true,?,?)", id, crateId, entityId,
        key.isEmpty() ? null : key, clean.isEmpty() ? null : clean, sentence,
        GraphModel.normalize(key.isEmpty() ? sentence : clean), Timestamp.from(now), actor, Timestamp.from(now));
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
      UUID id = addLocked(crateId, fact.entityId(), fact.field(), value, statement, actor);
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

  private static final String[] EXPORT = {"memory_entity_type", "memory_type_field", "memory_fact", "memory_fact_source", "memory_fact_conflict"};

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
      if (entity == null && "waiting".equals(row.get("status"))) mention = waitingMention(crateId, data, entryIds, row);
      jdbc.update("insert into memory_fact (id, crate_id, entity_id, mention_id, field, fact_value, statement, normalized,"
          + " status, time_hint, valid_from, valid_to, replaced_by, compared, created_at, confirmed, manual, edited_by)"
          + " values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
          ids.get((String) row.get("id")), crateId, entity, mention, row.get("field"), row.get("fact_value"),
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
  }

  /** The restored pending mention of the entry a waiting fact came from. */
  private UUID waitingMention(UUID crateId, Map<String, List<Map<String, Object>>> data, Map<UUID, UUID> entryIds,
      Map<String, Object> fact) {
    for (var source : data.getOrDefault("memory_fact_source", List.of())) {
      if (!fact.get("id").equals(source.get("fact_id"))) continue;
      UUID entry = entryIds.get(UUID.fromString((String) source.get("entry_id")));
      var found = jdbc.queryForList("select id from memory_entity_mention where crate_id = ? and entry_id = ? and"
          + " status = 'pending' order by created_at, name", UUID.class, crateId, entry);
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
