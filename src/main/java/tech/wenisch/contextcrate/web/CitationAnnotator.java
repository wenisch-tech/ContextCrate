package tech.wenisch.contextcrate.web;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tech.wenisch.contextcrate.answer.AnswerService;

/**
 * Turns each {@code [n]} citation marker whose number matches a known source into a Unicode superscript ({@code ¹}) attached to
 * the preceding word, and appends a reference list of the cited sources after a horizontal rule.
 *
 * <p>The OpenAI schema has no field for a source list, so the citation has to travel inside the message text. Superscript digits
 * are real characters rather than {@code <sup>} markup on purpose: the response is a plain string, and how it is displayed is
 * entirely the client's choice. Markup only renders where the client happens to support it, and an HTML tag that a client strips
 * or does not interpret would leave literal {@code <sup>[1]</sup>} noise in the text, which is worse than no formatting at all. A
 * superscript character displays as a superscript everywhere, including in clients that render nothing at all.
 *
 * <p>The reference list still uses Markdown links, where the failure mode is benign: a client that does not render Markdown shows
 * the title and URL as readable text.
 *
 * <p>Links are built from ContextCrate's own known source URIs, never from anything the model wrote, so a citation cannot point
 * somewhere the model hallucinated. A marker whose number does not match any source, or whose source URI is not a plain http(s)
 * link (an unresolvable Git commit reference, for instance), is left as plain {@code [n]} text and does not appear in the
 * reference list: there is nothing accurate to point it at.
 *
 * <p>Reference list entries keep the citation's own number rather than renumbering sequentially: if citations 1 and 3 were used
 * but not 2, the list reads {@code [1] ...} then {@code [3] ...}, so a marker in the body always matches the same number in the
 * list. (A Markdown ordered list would silently renumber non-consecutive items, which is why this is a plain bracketed list.)
 *
 * <p>The text may arrive in pieces, as the model writes it: {@link #push} returns what is safe to send so far and {@link #finish}
 * the rest plus the list. Only the end of the text that could still turn out to be (the start of) a marker is held back: the
 * spaces in front of it and as much of {@code [12} or {@code [SOURCE 12} as has arrived. However the text is cut into pieces the
 * output is the same as for the whole text at once ({@link #annotate}).
 */
final class CitationAnnotator {
  /**
   * An inline citation marker, with any horizontal whitespace in front of it so a superscript can be attached directly to the
   * preceding word the way a footnote mark is. The model is instructed to write {@code [n]} (AnswerService's {@code messages()}),
   * but the source delimiters it is shown in the prompt are {@code [SOURCE n] ... [END SOURCE n]}, so a model that imitates that
   * format instead is accepted too, exactly as the dashboard's own citation renderer tolerates.
   */
  private static final Pattern MARKER = Pattern.compile("([ \\t]*)\\[(?:SOURCE\\s+)?(\\d+)\\]");

  /**
   * The end of a text that could still become a marker: horizontal whitespace, then nothing, or a bracket followed by the digits or
   * the start of the word SOURCE that have arrived. It also accepts a little that is not a real marker start (such as {@code
   * [SOURCE12}); holding that back a moment longer does no harm.
   */
  private static final Pattern OPEN_END = Pattern.compile("[ \\t]*(?:\\[(?:\\d*|S(?:O(?:U(?:R(?:C(?:E\\s*\\d*)?)?)?)?)?)?)?$");

  /** Digits that fit an int with room to spare; a longer number cannot be one of the numbered sources. */
  private static final int MAX_MARKER_DIGITS = 9;

  /**
   * Superscript digits 0-9, indexed by the digit itself. Note when editing that these do not come from one contiguous Unicode
   * range: 1, 2 and 3 are U+00B9/U+00B2/U+00B3 in Latin-1 Supplement for historical reasons, while 0 and 4-9 are U+2070 and
   * U+2074-U+2079 in Superscripts and Subscripts. Arithmetic on a single base code point would therefore produce the wrong glyphs.
   */
  private static final char[] SUPERSCRIPT_DIGITS = {
    '⁰', '¹', '²', '³', '⁴',
    '⁵', '⁶', '⁷', '⁸', '⁹'
  };

  private final Map<Integer, AnswerService.Source> linkable = new HashMap<>();
  private final TreeSet<Integer> used = new TreeSet<>();
  /** The end of the text received so far that may still be the start of a marker. */
  private final StringBuilder held = new StringBuilder();
  /** The last character of the text already handled; the start of the text counts as the start of a line. */
  private char previous = '\n';

  CitationAnnotator(List<AnswerService.Source> sources) {
    if (sources != null)
      for (var source : sources)
        if (sourceLink(source.sourceUri()) != null) linkable.put(source.citation(), source);
  }

  /** The whole text annotated at once. */
  static String annotate(String text, List<AnswerService.Source> sources) {
    if (text == null || text.isBlank() || sources == null || sources.isEmpty()) return text;
    var annotator = new CitationAnnotator(sources);
    return annotator.push(text) + annotator.finish();
  }

  /** Whether any marker was turned into a citation so far. */
  boolean cited() {
    return !used.isEmpty();
  }

  /** The next piece of text, annotated as far as it can be told; what could still be the start of a marker is kept for the next call. */
  String push(String piece) {
    if (piece == null || piece.isEmpty()) return "";
    // Nothing can be a citation: send the text on at once instead of holding back its end.
    if (linkable.isEmpty()) return piece;
    held.append(piece);
    Matcher open = OPEN_END.matcher(held);
    int hold = open.find() ? open.start() : held.length();
    String ready = held.substring(0, hold);
    held.delete(0, hold);
    return rewrite(ready);
  }

  /** What was held back, and the reference list of the cited sources. */
  String finish() {
    return finish(true);
  }

  /** What was held back, and with {@code references} the reference list of the cited sources. */
  String finish(boolean references) {
    String rest = rewrite(held.toString());
    held.setLength(0);
    if (!references || used.isEmpty()) return rest;
    var list = new StringBuilder(rest).append("\n\n---\n\n");
    for (int n : used) {
      var source = linkable.get(n);
      String label = source.title() == null || source.title().isBlank() ? sourceLink(source.sourceUri()) : source.title();
      list.append("[").append(n).append("] [").append(label).append("](").append(sourceLink(source.sourceUri())).append(")\n");
    }
    // Only what follows the text is trimmed, never the text itself.
    return list.substring(0, list.length() - 1);
  }

  private String rewrite(String text) {
    if (text.isEmpty()) return "";
    Matcher matcher = MARKER.matcher(text);
    var out = new StringBuilder();
    int copied = 0;
    while (matcher.find()) {
      String digits = matcher.group(2);
      if (digits.length() > MAX_MARKER_DIGITS) continue;
      int n = Integer.parseInt(digits);
      if (!linkable.containsKey(n)) continue;
      used.add(n);
      // A footnote mark sits against the word it belongs to, so drop the space the model wrote before the marker, unless the
      // marker opens a line, where that space is indentation.
      char before = matcher.start() == 0 ? previous : text.charAt(matcher.start() - 1);
      out.append(text, copied, matcher.start()).append(before == '\n' ? matcher.group(1) : "").append(superscript(n));
      copied = matcher.end();
    }
    out.append(text, copied, text.length());
    previous = text.charAt(text.length() - 1);
    return out.toString();
  }

  /** Renders a citation number with superscript digits, so 12 becomes {@code ¹²}. */
  private static String superscript(int number) {
    StringBuilder rendered = new StringBuilder();
    for (char digit : Integer.toString(number).toCharArray()) rendered.append(SUPERSCRIPT_DIGITS[digit - '0']);
    return rendered.toString();
  }

  /** Mirrors the dashboard's sourceLink(): unwraps a Git source URI and rejects non-http(s) links. */
  private static String sourceLink(String sourceUri) {
    if (sourceUri == null) return null;
    return tech.wenisch.contextcrate.util.GitWebLinks.viewUrl(sourceUri);
  }
}
