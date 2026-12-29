package tech.wenisch.contextcrate.memory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.wenisch.contextcrate.graph.GraphModel;

/**
 * The types a memory crate knows and the fact fields each of them has. A crate that never saved a structure uses the
 * defaults. {@code OTHER} is built in, has no fields and takes every type that is not in the list; {@code USER} is the
 * human user and cannot be removed. Changing the structure never deletes a fact: facts of a removed field become loose
 * sentences and records of a removed type become {@code OTHER}. Permissions are checked by {@link MemoryService}.
 */
@Service
public class MemoryStructureService {
  public static final String USER = "USER", OTHER = "OTHER";
  public static final List<String> POLICIES = List.of("replace", "keep", "flag");
  static final int MAX_TYPES = 20, MAX_FIELDS = 40;

  /** A field whose value disagreements are handled by {@code policy}. */
  public record Field(String field, String label, String policy) {}

  /** @param hint tells the model when to choose this type */
  public record Type(String type, String label, String hint, List<Field> fields) {
    public Type {
      fields = fields == null ? List.of() : List.copyOf(fields);
    }
  }

  /** What saving a structure would move: facts that lose their field and records that lose their type. */
  public record Usage(Map<String, Long> records, Map<String, Long> facts) {}

  private static Field replace(String field, String label) { return new Field(field, label, "replace"); }

  private static final Field EMPLOYER = replace("employer", "Employer"), JOB = replace("job_title", "Job title"),
      RESIDENCE = replace("residence", "Residence"), PHONE = replace("phone", "Phone"), EMAIL = replace("email", "Email"),
      OWNER = replace("owner", "Owner"), BIRTHDAY = new Field("birthday", "Birthday", "flag");

  public static final List<Type> DEFAULTS = List.of(
      new Type(USER, "User", "The human user of this memory.", List.of(EMPLOYER, JOB, RESIDENCE, PHONE, EMAIL,
          replace("language", "Language"), new Field("relationship_status", "Relationship status", "keep"),
          new Field("diet", "Diet", "flag"), BIRTHDAY)),
      new Type("PERSON", "Person", "Another human being.", List.of(EMPLOYER, JOB, RESIDENCE, PHONE, EMAIL,
          replace("relation_to_user", "Relation to the user"), BIRTHDAY)),
      new Type("ORGANIZATION", "Organization", "A company, team, institution or club.", List.of(
          replace("industry", "Industry"), replace("website", "Website"), replace("headquarters", "Headquarters"),
          replace("contact_person", "Contact person"))),
      new Type("PROJECT", "Project", "A piece of work with a goal.", List.of(replace("status", "Status"), OWNER,
          replace("deadline", "Deadline"), replace("repository", "Repository"))),
      new Type("PRODUCT", "Product / System", "Software, a service, a device or a system.", List.of(
          replace("version", "Version"), OWNER, replace("environment", "Environment"), replace("url", "URL"))),
      new Type("PLACE", "Place", "A location.", List.of(replace("address", "Address"), new Field("country", "Country", "flag"))));

  private static final Map<String, String> SYNONYMS = Map.of("SYSTEM", "PRODUCT", "COMPONENT", "PRODUCT",
      "TECHNOLOGY", "PRODUCT", "LOCATION", "PLACE", "COMPANY", "ORGANIZATION", "ORGANISATION", "ORGANIZATION",
      "HUMAN", "PERSON");

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;

  public MemoryStructureService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  public List<Type> types(UUID crateId) {
    Map<String, List<Field>> fields = new LinkedHashMap<>();
    jdbc.query("select type, field, label, policy from memory_type_field where crate_id = ? order by position, field",
        rs -> { fields.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
            .add(new Field(rs.getString(2), rs.getString(3), rs.getString(4))); }, crateId);
    var stored = jdbc.query("select type, label, hint from memory_entity_type where crate_id = ? order by position, type",
        (rs, i) -> new Type(rs.getString(1), rs.getString(2), rs.getString(3), fields.getOrDefault(rs.getString(1), List.of())),
        crateId);
    return stored.isEmpty() ? DEFAULTS : stored;
  }

  public List<Field> fields(UUID crateId, String type) {
    return types(crateId).stream().filter(t -> t.type().equals(type)).findFirst().map(Type::fields).orElse(List.of());
  }

  /** The type of this crate that {@code name} means, by key or label; {@code OTHER} when there is none. */
  public String resolveType(UUID crateId, String name) {
    String key = EntityNames.type(name);
    var types = types(crateId);
    for (var type : types)
      if (type.type().equals(key) || EntityNames.type(type.label()).equals(key)) return type.type();
    String synonym = SYNONYMS.get(key);
    return synonym != null && types.stream().anyMatch(t -> t.type().equals(synonym)) ? synonym : OTHER;
  }

  public Usage usage(UUID crateId) {
    Map<String, Long> records = new LinkedHashMap<>(), facts = new LinkedHashMap<>();
    jdbc.query("select type, count(*) from memory_entity where crate_id = ? group by type",
        rs -> { records.put(rs.getString(1), rs.getLong(2)); }, crateId);
    jdbc.query("select e.type, f.field, count(*) from memory_fact f join memory_entity e on e.id = f.entity_id"
        + " where f.crate_id = ? and f.field is not null group by e.type, f.field",
        rs -> { facts.put(rs.getString(1) + "." + rs.getString(2), rs.getLong(3)); }, crateId);
    return new Usage(records, facts);
  }

  /** Replaces the structure of a crate. Entries without a label are dropped. */
  public List<Type> save(UUID crateId, List<Type> requested) {
    var clean = clean(requested);
    transaction.executeWithoutResult(status -> {
      jdbc.queryForList("select id from crate where id = ? for update", crateId);
      write(crateId, clean);
      var keys = clean.stream().map(Type::type).toList();
      for (var row : jdbc.queryForList("select id, type from memory_entity where crate_id = ?", crateId))
        if (!keys.contains(row.get("type")) && !OTHER.equals(row.get("type")))
          jdbc.update("update memory_entity set type = ? where id = ?", OTHER, row.get("id"));
      loosenFacts(crateId, clean);
    });
    return types(crateId);
  }

  /**
   * Facts whose record's type no longer has their field become loose sentences; those that connect two records stay
   * connections, under the field's key as predicate.
   */
  void loosenFacts(UUID crateId, List<Type> types) {
    var allowed = new java.util.HashSet<String>();
    types.forEach(t -> t.fields().forEach(f -> allowed.add(t.type() + "." + f.field())));
    for (var row : jdbc.queryForList("select f.id, f.field, f.statement, f.object_entity_id, f.object_mention_id, e.type"
        + " from memory_fact f join memory_entity e on e.id = f.entity_id where f.crate_id = ? and f.field is not null",
        crateId)) {
      if (allowed.contains(row.get("type") + "." + row.get("field"))) continue;
      if (row.get("object_entity_id") == null && row.get("object_mention_id") == null) {
        jdbc.update("update memory_fact set field = null, normalized = ?, compared = true where id = ?",
            GraphModel.normalize((String) row.get("statement")), row.get("id"));
        continue;
      }
      String key = (String) row.get("field");
      jdbc.update("update memory_fact set field = null, predicate = ? where id = ?", key, row.get("id"));
      boolean stillAField = types.stream().anyMatch(t -> t.fields().stream().anyMatch(f -> f.field().equals(key)));
      if (!stillAField && jdbc.queryForObject("select count(*) from memory_predicate where crate_id = ? and"
          + " predicate_key = ?", Long.class, crateId, key) == 0)
        jdbc.update("insert into memory_predicate (crate_id, predicate_key, label, created_at) values (?,?,?,?)", crateId,
            key, key.replace('_', ' '), java.sql.Timestamp.from(java.time.Instant.now()));
    }
  }

  /** Writes the rows only; used by {@link #save} and by the restore of a backup. */
  void write(UUID crateId, List<Type> types) {
    jdbc.update("delete from memory_type_field where crate_id = ?", crateId);
    jdbc.update("delete from memory_entity_type where crate_id = ?", crateId);
    int position = 0;
    for (var type : types) {
      jdbc.update("insert into memory_entity_type (crate_id, type, label, hint, position) values (?,?,?,?,?)", crateId,
          type.type(), type.label(), type.hint(), position++);
      int order = 0;
      for (var field : type.fields())
        jdbc.update("insert into memory_type_field (crate_id, type, field, label, policy, position) values (?,?,?,?,?,?)",
            crateId, type.type(), field.field(), field.label(), field.policy(), order++);
    }
  }

  private static List<Type> clean(List<Type> requested) {
    var types = new LinkedHashMap<String, Type>();
    for (var type : requested == null ? List.<Type>of() : requested) {
      String label = clip(type.label(), 100);
      String key = type.type() == null || type.type().isBlank() ? EntityNames.type(label) : EntityNames.type(type.type());
      if (label.isEmpty() || EntityNames.UNKNOWN.equals(key)) continue;
      if (OTHER.equals(key)) throw new IllegalArgumentException("The type Other is built in and cannot be defined");
      var fields = new LinkedHashMap<String, Field>();
      for (var field : type.fields()) {
        String fieldLabel = clip(field.label(), 100);
        String fieldKey = fieldKey(field.field() == null || field.field().isBlank() ? fieldLabel : field.field());
        if (fieldLabel.isEmpty() || fieldKey.isEmpty()) continue;
        if (!POLICIES.contains(field.policy()))
          throw new IllegalArgumentException("A field policy must be replace, keep or flag");
        if (fields.putIfAbsent(fieldKey, new Field(fieldKey, fieldLabel, field.policy())) != null)
          throw new IllegalArgumentException("The field " + fieldLabel + " appears twice in " + label);
      }
      if (fields.size() > MAX_FIELDS) throw new IllegalArgumentException("At most " + MAX_FIELDS + " fields per type");
      if (types.putIfAbsent(key, new Type(key, label, clip(type.hint(), 300), new ArrayList<>(fields.values()))) != null)
        throw new IllegalArgumentException("The type " + label + " appears twice");
    }
    if (!types.containsKey(USER)) throw new IllegalArgumentException("The type User cannot be removed");
    if (types.size() > MAX_TYPES) throw new IllegalArgumentException("At most " + MAX_TYPES + " types are allowed");
    return new ArrayList<>(types.values());
  }

  static String fieldKey(String name) {
    String key = GraphModel.normalize(name == null ? "" : name.replace('_', ' ')).replace(' ', '_');
    return key.length() > 60 ? key.substring(0, 60) : key;
  }

  private static String clip(String value, int max) {
    String text = value == null ? "" : value.strip();
    return text.length() > max ? text.substring(0, max) : text;
  }
}
