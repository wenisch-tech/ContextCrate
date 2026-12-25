package tech.wenisch.contextcrate.memory;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import tech.wenisch.contextcrate.graph.GraphModel;

/** Name comparison for entity resolution. */
final class EntityNames {
  private static final Set<String> TITLES = Set.of("dr", "prof", "herr", "frau", "mr", "mrs", "ms");
  static final double SIMILARITY_THRESHOLD = 0.85;
  static final String UNKNOWN = "UNKNOWN";

  private EntityNames() {}

  /** {@link GraphModel#normalize} without leading titles; at least one word is kept. */
  static String normalize(String name) {
    String[] words = GraphModel.normalize(name).split(" ");
    int from = 0;
    while (from < words.length - 1 && TITLES.contains(words[from])) from++;
    return String.join(" ", Arrays.copyOfRange(words, from, words.length));
  }

  static String type(String type) {
    if (type == null || type.isBlank()) return UNKNOWN;
    String value = type.strip().toUpperCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "_");
    return value.length() > 60 ? value.substring(0, 60) : value;
  }

  static boolean compatible(String a, String b) {
    return a.equals(b) || MemoryStructureService.OTHER.equals(a) || MemoryStructureService.OTHER.equals(b);
  }

  /** Two different normalized names that may still mean the same: spelled alike, or one is part of the other. */
  static boolean similar(String a, String b) {
    var first = new HashSet<>(Arrays.asList(a.split(" ")));
    var second = new HashSet<>(Arrays.asList(b.split(" ")));
    return first.containsAll(second) || second.containsAll(first) || jaroWinkler(a, b) >= SIMILARITY_THRESHOLD;
  }

  static double jaroWinkler(String a, String b) {
    if (a.equals(b)) return 1;
    int window = Math.max(0, Math.max(a.length(), b.length()) / 2 - 1);
    boolean[] inA = new boolean[a.length()], inB = new boolean[b.length()];
    int matches = 0;
    for (int i = 0; i < a.length(); i++)
      for (int j = Math.max(0, i - window); j < Math.min(b.length(), i + window + 1); j++)
        if (!inB[j] && a.charAt(i) == b.charAt(j)) {
          inA[i] = inB[j] = true;
          matches++;
          break;
        }
    if (matches == 0) return 0;
    int transposed = 0;
    for (int i = 0, j = 0; i < a.length(); i++) {
      if (!inA[i]) continue;
      while (!inB[j]) j++;
      if (a.charAt(i) != b.charAt(j++)) transposed++;
    }
    double m = matches;
    double jaro = (m / a.length() + m / b.length() + (m - transposed / 2.0) / m) / 3;
    int prefix = 0;
    while (prefix < Math.min(4, Math.min(a.length(), b.length())) && a.charAt(prefix) == b.charAt(prefix)) prefix++;
    return jaro + prefix * 0.1 * (1 - jaro);
  }
}
