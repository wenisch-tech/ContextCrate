package tech.wenisch.contextcrate.util;

import java.util.List;
import java.util.regex.Pattern;

/** Include and exclude patterns for files of repositories and buckets. */
public final class PathGlobs {
  private PathGlobs() {}

  public static boolean included(String path, List<String> includes, List<String> excludes) {
    boolean include = includes.stream().anyMatch(pattern -> glob(pattern).matcher(path).matches());
    return include && excludes.stream().noneMatch(pattern -> glob(pattern).matcher(path).matches());
  }

  /**
   * Glob with gitignore-like conveniences: {@code *.java} matches in any directory, a trailing
   * slash matches a whole directory, {@code **}/ matches zero or more directories.
   */
  public static Pattern glob(String value) {
    String normalized = value.strip().replace('\\', '/');
    if (normalized.startsWith("/")) normalized = normalized.substring(1);
    else if (!normalized.contains("/") && !normalized.equals("**")) normalized = "**/" + normalized;
    if (normalized.endsWith("/")) normalized = normalized + "**";
    StringBuilder regex = new StringBuilder("^");
    for (int i = 0; i < normalized.length(); i++) {
      char c = normalized.charAt(i);
      if (c == '*') {
        if (i + 1 < normalized.length() && normalized.charAt(i + 1) == '*') {
          if (i + 2 < normalized.length() && normalized.charAt(i + 2) == '/') {
            regex.append("(?:.*/)?");
            i += 2;
          } else {
            regex.append(".*");
            i++;
          }
        } else regex.append("[^/]*");
      } else if (c == '?') regex.append("[^/]");
      else regex.append(Pattern.quote(String.valueOf(c)));
    }
    return Pattern.compile(regex.append("$").toString());
  }
}
