package tech.wenisch.contextcrate.memory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Follows the current facts from record to record and flattens what it finds into lines, one per path:
 * {@code Anna -employer-> Corvus -headquarters-> Berlin}. A connection that points at the walked record reads
 * {@code Anna <-knows- user}. Permissions are checked by the callers.
 */
@Service
public class MemoryGraphService {
  /** Keeps a record that everything is connected to from filling the answer. */
  static final int MAX_EDGES_PER_RECORD = 25, MAX_RECORDS = 300;

  /**
   * @param start the record the line begins at
   * @param facts the facts the line shows
   * @param records the records the line names
   * @param sources the entries those facts come from
   */
  public record Path(String line, UUID start, List<UUID> facts, Set<UUID> records, List<UUID> sources) {}

  /** One fact seen from the record it was reached from; {@code other} is null when the object is a text. */
  private record Step(UUID fact, String relation, boolean incoming, UUID other, String text, boolean followed) {}

  static final int MAX_NODES = 1_000;

  /** A record of the graph page; the names follow what the graph viewer reads. */
  public record Node(UUID id, String name, String type, int size, int documents, int degree, List<UUID> communities) {}

  public record Edge(String id, UUID source, UUID target, double weight) {}

  public record View(String status, boolean truncated, int totalNodes, int levels, List<Node> nodes, List<Edge> edges,
      List<Object> communities) {}

  public record Neighbour(UUID id, String name, String type, String relation, boolean incoming) {}

  public record Value(String relation, String value) {}

  /** @param url the record's page */
  public record Detail(UUID id, String name, String type, int degree, List<Neighbour> neighbours, List<Value> values,
      List<Object> communities, List<Object> chunks, String url) {}

  private final JdbcTemplate jdbc;

  public MemoryGraphService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * The paths of at most {@code depth} connections that lead away from the starts, in the order of the starts. Only
   * paths that lead from one record to another are returned; a lone value of a start is left to the list of facts.
   * The user's record is not walked through unless it is a start.
   */
  public List<Path> paths(UUID crateId, Collection<UUID> starts, int depth) {
    var visited = new LinkedHashSet<UUID>(starts);
    var steps = new HashMap<UUID, List<Step>>();
    var used = new HashSet<UUID>();
    UUID user = MemoryFactService.userId(crateId);
    List<UUID> frontier = new ArrayList<>(visited);
    for (int hop = 0; hop < depth; hop++) {
      var expand = frontier.stream().filter(id -> !id.equals(user) || starts.contains(user)).toList();
      if (expand.isEmpty()) break;
      var rows = edges(crateId, expand);
      var next = new ArrayList<UUID>();
      for (UUID record : expand) {
        int count = 0;
        for (var row : rows) {
          UUID fact = (UUID) row.get("id"), subject = (UUID) row.get("entity_id"), object = (UUID) row.get("object_entity_id");
          boolean outgoing = record.equals(subject);
          if (!outgoing && !record.equals(object) || used.contains(fact)) continue;
          if (count++ == MAX_EDGES_PER_RECORD) break;
          used.add(fact);
          UUID other = outgoing ? object : subject;
          boolean followed = other != null && visited.size() < MAX_RECORDS && visited.add(other);
          if (followed) next.add(other);
          steps.computeIfAbsent(record, id -> new ArrayList<>()).add(new Step(fact, (String) row.get("relation"), !outgoing,
              other, other == null ? (String) row.get("fact_value") : null, followed));
        }
      }
      frontier = next;
    }
    if (steps.isEmpty()) return List.of();
    var names = names(crateId, visited);
    var sources = sources(used);
    var paths = new ArrayList<Path>();
    for (UUID start : starts)
      if (names.containsKey(start))
        walk(start, names.get(start), false, List.of(), Set.of(start), steps, names, sources, start, paths);
    return paths;
  }

  private void walk(UUID record, String prefix, boolean connected, List<UUID> facts, Set<UUID> records,
      Map<UUID, List<Step>> steps, Map<UUID, String> names, Map<UUID, List<UUID>> sources, UUID start, List<Path> paths) {
    // What ends here is joined by relation and direction: "-works on-> Falcon, Heron".
    var ends = new LinkedHashMap<String, List<Step>>();
    for (var step : steps.getOrDefault(record, List.of())) {
      String arrow = step.incoming() ? " <-" + step.relation() + "- " : " -" + step.relation() + "-> ";
      if (step.followed() && steps.containsKey(step.other()))
        walk(step.other(), prefix + arrow + names.get(step.other()), true, with(facts, step.fact()),
            with(records, step.other()), steps, names, sources, start, paths);
      else ends.computeIfAbsent(arrow, a -> new ArrayList<>()).add(step);
    }
    ends.forEach((arrow, group) -> {
      if (!connected && group.stream().allMatch(s -> s.other() == null)) return;
      var shown = new ArrayList<>(facts);
      var named = new LinkedHashSet<>(records);
      var last = new ArrayList<String>();
      for (var step : group) {
        // A lone value of the start belongs to the list of facts.
        if (!connected && step.other() == null) continue;
        shown.add(step.fact());
        if (step.other() != null) named.add(step.other());
        last.add(step.other() == null ? step.text() : names.get(step.other()));
      }
      var entries = new LinkedHashSet<UUID>();
      shown.forEach(fact -> entries.addAll(sources.getOrDefault(fact, List.of())));
      paths.add(new Path(prefix + arrow + String.join(", ", last), start, shown, named, List.copyOf(entries)));
    });
  }

  /** The records that current facts connect, the most connected first, and one edge per connected pair. */
  public View view(UUID crateId) {
    var pairs = new LinkedHashMap<List<UUID>, Integer>();
    var degrees = new HashMap<UUID, Integer>();
    jdbc.query("select entity_id, object_entity_id from memory_fact where crate_id = ? and status = 'current' and entity_id"
        + " is not null and object_entity_id is not null and coalesce(field, predicate) is not null order by valid_from, id",
        rs -> {
          UUID from = rs.getObject(1, UUID.class), to = rs.getObject(2, UUID.class);
          var pair = from.compareTo(to) < 0 ? List.of(from, to) : List.of(to, from);
          pairs.merge(pair, 1, Integer::sum);
          degrees.merge(from, 1, Integer::sum);
          degrees.merge(to, 1, Integer::sum);
        }, crateId);
    var kept = degrees.keySet().stream()
        .sorted(java.util.Comparator.<UUID>comparingInt(degrees::get).reversed().thenComparing(id -> id))
        .limit(MAX_NODES).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    var records = records(crateId, kept);
    var nodes = kept.stream().filter(records::containsKey)
        .map(id -> new Node(id, records.get(id)[0], records.get(id)[1], degrees.get(id), 0, degrees.get(id), List.of()))
        .toList();
    var edges = pairs.entrySet().stream().filter(e -> kept.containsAll(e.getKey()))
        .map(e -> new Edge(e.getKey().get(0) + "-" + e.getKey().get(1), e.getKey().get(0), e.getKey().get(1), e.getValue()))
        .toList();
    return new View("READY", kept.size() < degrees.size(), degrees.size(), 0, nodes, edges, List.of());
  }

  /** What one record is connected to, in both directions, and its plain values. */
  public Detail detail(UUID crateId, UUID record) {
    var self = records(crateId, Set.of(record)).get(record);
    if (self == null) throw new java.util.NoSuchElementException("No record " + record + " exists in this crate.");
    var rows = edges(crateId, List.of(record));
    var others = new HashSet<UUID>();
    for (var row : rows) {
      UUID other = other(row, record);
      if (other != null) others.add(other);
    }
    var records = records(crateId, others);
    var neighbours = new ArrayList<Neighbour>();
    var values = new ArrayList<Value>();
    for (var row : rows) {
      UUID other = other(row, record);
      String relation = (String) row.get("relation");
      if (other != null && records.containsKey(other))
        neighbours.add(new Neighbour(other, records.get(other)[0], records.get(other)[1], relation,
            !record.equals(row.get("entity_id"))));
      else if (record.equals(row.get("entity_id"))) values.add(new Value(relation, (String) row.get("fact_value")));
    }
    return new Detail(record, self[0], self[1], neighbours.size(), neighbours, values, List.of(), List.of(),
        "/crates/" + crateId + "/memory/records/" + record);
  }

  private static UUID other(Map<String, Object> row, UUID record) {
    return record.equals(row.get("entity_id")) ? (UUID) row.get("object_entity_id") : (UUID) row.get("entity_id");
  }

  /** Name and type per record. */
  private Map<UUID, String[]> records(UUID crateId, Set<UUID> ids) {
    var result = new HashMap<UUID, String[]>();
    if (ids.isEmpty()) return result;
    var arguments = new ArrayList<Object>();
    arguments.add(crateId);
    arguments.addAll(ids);
    jdbc.query("select id, name, type from memory_entity where crate_id = ? and id in ("
        + String.join(",", Collections.nCopies(ids.size(), "?")) + ")",
        rs -> { result.put(rs.getObject(1, UUID.class), new String[] {rs.getString(2), rs.getString(3)}); },
        arguments.toArray());
    return result;
  }

  private static <T> List<T> with(List<T> list, T more) {
    var result = new ArrayList<>(list);
    result.add(more);
    return result;
  }

  private static Set<UUID> with(Set<UUID> set, UUID more) {
    var result = new LinkedHashSet<>(set);
    result.add(more);
    return result;
  }

  private List<Map<String, Object>> edges(UUID crateId, List<UUID> records) {
    String in = String.join(",", Collections.nCopies(records.size(), "?"));
    var arguments = new ArrayList<Object>();
    arguments.add(crateId);
    arguments.addAll(records);
    arguments.addAll(records);
    return jdbc.queryForList("select id, entity_id, object_entity_id, fact_value, replace(coalesce(field, predicate), '_', ' ')"
        + " as relation from memory_fact where crate_id = ? and status = 'current' and entity_id is not null and"
        + " coalesce(field, predicate) is not null and (object_entity_id is not null or fact_value is not null) and"
        + " (entity_id in (" + in + ") or object_entity_id in (" + in + ")) order by valid_from desc, created_at desc, id",
        arguments.toArray());
  }

  private Map<UUID, String> names(UUID crateId, Set<UUID> records) {
    var names = new HashMap<UUID, String>();
    if (records.isEmpty()) return names;
    var arguments = new ArrayList<Object>();
    arguments.add(crateId);
    arguments.addAll(records);
    jdbc.query("select id, name from memory_entity where crate_id = ? and id in ("
        + String.join(",", Collections.nCopies(records.size(), "?")) + ")",
        rs -> { names.put(rs.getObject(1, UUID.class), rs.getString(2)); }, arguments.toArray());
    return names;
  }

  private Map<UUID, List<UUID>> sources(Set<UUID> facts) {
    var sources = new HashMap<UUID, List<UUID>>();
    if (facts.isEmpty()) return sources;
    jdbc.query("select fact_id, entry_id from memory_fact_source where fact_id in ("
        + String.join(",", Collections.nCopies(facts.size(), "?")) + ")",
        rs -> { sources.computeIfAbsent(rs.getObject(1, UUID.class), id -> new ArrayList<>()).add(rs.getObject(2, UUID.class)); },
        facts.toArray());
    return sources;
  }
}
