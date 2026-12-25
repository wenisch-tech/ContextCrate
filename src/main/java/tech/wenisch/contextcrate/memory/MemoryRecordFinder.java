package tech.wenisch.contextcrate.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.config.CrateContext;
import tech.wenisch.contextcrate.embedding.EmbeddingProvider;
import tech.wenisch.contextcrate.graph.GraphModel;

/**
 * Which records a question is about: those whose name or alias occurs in it, otherwise those whose record text is
 * clearly closer to it than the rest, and a short list of the other names on record so that the agent can ask.
 */
@Service
public class MemoryRecordFinder {
  private static final Logger log = LoggerFactory.getLogger(MemoryRecordFinder.class);
  static final int MAX_NAMED = 5, MAX_POSSIBLE = 2, MAX_KNOWN = 50, REFRESH_BATCH = 50;
  /**
   * Cut-offs for the similarity fallback. multilingual-e5-small scores unrelated pairs high as well, so what counts is
   * how far a record stands out from the average of all records. On a small sample of 8 records and 14 English and German
   * questions, related ones stood out by 0.038 to 0.095 and unrelated ones by at most 0.042. With fewer than three
   * records there is no average to stand out from, so a higher similarity is asked for.
   */
  static final double MINIMUM_SIMILARITY = 0.75, MARGIN = 0.045, MINIMUM_ALONE = 0.82;

  public record Found(List<UUID> named, List<UUID> possible) {
    public static final Found NONE = new Found(List.of(), List.of());
  }

  private final JdbcTemplate jdbc;
  private final EmbeddingProvider embeddings;

  public MemoryRecordFinder(JdbcTemplate jdbc, EmbeddingProvider embeddings) {
    this.jdbc = jdbc;
    this.embeddings = embeddings;
  }

  public Found find(UUID crateId, String query) {
    if (query == null || query.isBlank()) return Found.NONE;
    var named = named(crateId, query);
    return named.isEmpty() ? new Found(named, similar(crateId, query)) : new Found(named, List.of());
  }

  /** Whole-word matches of names and aliases, the longest first; a shorter name inside a matched one does not count. */
  private List<UUID> named(UUID crateId, String query) {
    String text = " " + GraphModel.normalize(query) + " ";
    var aliases = jdbc.queryForList("select entity_id, normalized_alias from memory_entity_alias where crate_id = ?", crateId);
    aliases.sort(Comparator.comparingInt((Map<String, Object> row) -> ((String) row.get("normalized_alias")).length()).reversed());
    var found = new LinkedHashSet<UUID>();
    List<String> matched = new ArrayList<>();
    for (var row : aliases) {
      String alias = (String) row.get("normalized_alias");
      if (alias.length() < 2 || !text.contains(" " + alias + " ")) continue;
      // The same name can belong to two records; both are meant then.
      if (matched.stream().anyMatch(m -> !m.equals(alias) && (" " + m + " ").contains(" " + alias + " "))) continue;
      matched.add(alias);
      found.add((UUID) row.get("entity_id"));
      if (found.size() == MAX_NAMED) break;
    }
    return List.copyOf(found);
  }

  private List<UUID> similar(UUID crateId, String query) {
    try (var ignored = CrateContext.use(crateId)) {
      if (!embeddings.available()) return List.of();
      var rows = jdbc.queryForList("select id, embedding from memory_entity where crate_id = ? and embedding is not null",
          crateId);
      if (rows.isEmpty()) return List.of();
      float[] vector = embeddings.embedQuery(query);
      Map<UUID, Double> scores = new LinkedHashMap<>();
      for (var row : rows) {
        float[] other = decode((String) row.get("embedding"));
        if (other.length != vector.length) continue;
        double dot = 0;
        for (int i = 0; i < vector.length; i++) dot += vector[i] * other[i];
        scores.put((UUID) row.get("id"), dot);
      }
      double average = scores.values().stream().mapToDouble(Double::doubleValue).average().orElse(0);
      return scores.entrySet().stream()
          .filter(e -> scores.size() < 3 ? e.getValue() >= MINIMUM_ALONE
              : e.getValue() >= MINIMUM_SIMILARITY && e.getValue() - average >= MARGIN)
          .sorted(Map.Entry.<UUID, Double>comparingByValue(Comparator.reverseOrder()))
          .limit(MAX_POSSIBLE).map(Map.Entry::getKey).toList();
    } catch (Exception e) {
      log.warn("Finding memory records by similarity failed: crate={}: {}", crateId, e.toString());
      return List.of();
    }
  }

  /** The other names on record, the recently and often mentioned first. */
  public List<String> knownNames(UUID crateId, Set<UUID> without) {
    var rows = jdbc.queryForList("select e.id, e.name, max(d.created_at) as seen, count(m.id) as mentions from memory_entity e"
        + " left join memory_entity_mention m on m.entity_id = e.id left join normalized_document d on d.id = m.entry_id"
        + " where e.crate_id = ? and e.type <> 'USER' group by e.id, e.name order by seen desc nulls last, mentions desc, e.name", crateId);
    return rows.stream().filter(row -> !without.contains((UUID) row.get("id"))).map(row -> (String) row.get("name"))
        .distinct().limit(MAX_KNOWN).toList();
  }

  /** What a record is compared by: name, type, aliases and what is currently known. */
  private Map<UUID, String> texts(UUID crateId) {
    Map<UUID, StringBuilder> texts = new LinkedHashMap<>();
    jdbc.query("select id, name, type from memory_entity where crate_id = ? order by id", rs -> {
      texts.put(rs.getObject(1, UUID.class), new StringBuilder(rs.getString(2)).append(" (").append(rs.getString(3).toLowerCase()).append(")"));
    }, crateId);
    jdbc.query("select entity_id, alias from memory_entity_alias where crate_id = ? order by alias", rs -> {
      var text = texts.get(rs.getObject(1, UUID.class));
      if (text != null) text.append(", ").append(rs.getString(2));
    }, crateId);
    jdbc.query("select entity_id, statement from memory_fact where crate_id = ? and status = 'current' order by created_at, id", rs -> {
      var text = texts.get(rs.getObject(1, UUID.class));
      if (text != null && text.length() < 1_500) text.append(". ").append(rs.getString(2));
    }, crateId);
    Map<UUID, String> result = new LinkedHashMap<>();
    texts.forEach((id, text) -> result.put(id, text.toString()));
    return result;
  }

  /** Embeds the records of a crate whose text or model changed; a batch per call. */
  public void refresh(UUID crateId) {
    try (var ignored = CrateContext.use(crateId)) {
      if (!embeddings.available()) return;
      var model = embeddings.descriptor().modelId() + ":" + embeddings.descriptor().version();
      Map<UUID, String> stored = new java.util.HashMap<>();
      jdbc.query("select id, embedding_key from memory_entity where crate_id = ?",
          rs -> { stored.put(rs.getObject(1, UUID.class), rs.getString(2)); }, crateId);
      var ids = new ArrayList<UUID>();
      var keys = new ArrayList<String>();
      var changed = new ArrayList<String>();
      for (var entry : texts(crateId).entrySet()) {
        String key = sha(model + "\n" + entry.getValue());
        if (key.equals(stored.get(entry.getKey()))) continue;
        ids.add(entry.getKey());
        keys.add(key);
        changed.add(entry.getValue());
        if (ids.size() == REFRESH_BATCH) break;
      }
      if (ids.isEmpty()) return;
      var vectors = embeddings.embedDocuments(changed);
      for (int i = 0; i < ids.size(); i++)
        jdbc.update("update memory_entity set embedding = ?, embedding_key = ? where id = ?", encode(vectors.get(i)),
            keys.get(i), ids.get(i));
    } catch (Exception e) {
      log.warn("Embedding memory records failed: crate={}: {}", crateId, e.toString());
    }
  }

  private static String encode(float[] vector) {
    var buffer = java.nio.ByteBuffer.allocate(vector.length * 4);
    buffer.asFloatBuffer().put(vector);
    return java.util.Base64.getEncoder().encodeToString(buffer.array());
  }

  private static float[] decode(String text) {
    var buffer = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(text)).asFloatBuffer();
    float[] vector = new float[buffer.remaining()];
    buffer.get(vector);
    return vector;
  }

  private static String sha(String value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }
}
