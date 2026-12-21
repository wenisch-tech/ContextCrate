package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.answer.AnswerService.Source;

/**
 * Citations are rewritten while the answer is still being written, so a marker can arrive in pieces. Whatever the pieces,
 * the client must see exactly what it would have seen had the whole text arrived at once, and that in turn must be what the
 * endpoint produced before it streamed. {@link #reference} is that earlier batch algorithm, kept here unchanged.
 */
class CitationAnnotatorTest {
  private static final Pattern CITATION = Pattern.compile("([ \\t]*)\\[(?:SOURCE\\s+)?(\\d+)\\]");
  private static final char[] SUPERSCRIPT = {'⁰', '¹', '²', '³', '⁴', '⁵', '⁶', '⁷', '⁸', '⁹'};

  private static final List<Source> SOURCES = List.of(
      source(1, "Retention policy", "https://example.com/retention"),
      source(2, null, "https://example.com/two"),
      source(12, "Twelve", "https://example.com/twelve"),
      // Not an http(s) link, so a citation of it stays plain text.
      source(3, "Local", "file:///etc/hosts"));

  private static Source source(int citation, String title, String uri) {
    return new Source(citation, null, null, null, title, uri, null, null, 0f, null);
  }

  /** The endpoint's own batch algorithm from before answers were streamed. */
  private static String reference(String text, List<Source> sources) {
    if (text == null || text.isBlank() || sources.isEmpty()) return text;
    Map<Integer, Source> linkable = new HashMap<>();
    for (var source : sources) if (source.viewUrl() != null) linkable.put(source.citation(), source);
    if (linkable.isEmpty()) return text;

    Matcher matcher = CITATION.matcher(text);
    StringBuilder body = new StringBuilder();
    var used = new TreeSet<Integer>();
    while (matcher.find()) {
      // The one deliberate change to the old algorithm: a number that long used to throw instead of being left alone.
      int n = matcher.group(2).length() > 9 ? -1 : Integer.parseInt(matcher.group(2));
      if (!linkable.containsKey(n)) {
        matcher.appendReplacement(body, Matcher.quoteReplacement(matcher.group()));
        continue;
      }
      used.add(n);
      boolean opensLine = matcher.start() == 0 || text.charAt(matcher.start() - 1) == '\n';
      StringBuilder mark = new StringBuilder(opensLine ? matcher.group(1) : "");
      for (char digit : Integer.toString(n).toCharArray()) mark.append(SUPERSCRIPT[digit - '0']);
      matcher.appendReplacement(body, Matcher.quoteReplacement(mark.toString()));
    }
    matcher.appendTail(body);
    if (used.isEmpty()) return body.toString();

    body.append("\n\n---\n\n");
    for (int n : used) {
      var source = linkable.get(n);
      String label = source.title() == null || source.title().isBlank() ? source.viewUrl() : source.title();
      body.append("[").append(n).append("] [").append(label).append("](").append(source.viewUrl()).append(")\n");
    }
    return body.toString().stripTrailing();
  }

  /** Feeds the pieces through the incremental form and returns what a client would have received, joined. */
  private static String streamed(List<String> pieces, List<Source> sources) {
    var annotator = new CitationAnnotator(sources);
    var out = new StringBuilder();
    for (String piece : pieces) out.append(annotator.push(piece));
    return out.append(annotator.finish()).toString();
  }

  private static List<String> everyCharacter(String text) {
    var pieces = new ArrayList<String>();
    for (int i = 0; i < text.length(); i++) pieces.add(text.substring(i, i + 1));
    return pieces;
  }

  private static List<String> atEveryCut(String text, int cut) {
    return List.of(text.substring(0, cut), text.substring(cut));
  }

  private static final List<String> EDGE_CASES = List.of(
      "Retention is seven years [1].",
      "Retention is seven years [1][2] and more [12].",
      "As stated [SOURCE 2], and again [SOURCE   12].",
      "An unknown source [99] stays, and so does [3] because it has no link.",
      "[1] opens the text",
      "  [1] indented opening\n  [2] and a second line\n\t[12] and a tab",
      "no space before[1] and several   spaces   [2]  .",
      "stray [ bracket, a [SOURCE and a [12 that never close, then [1].",
      "[SOURCE\n2] across a line break, then [\n1]",
      "array[0] and [x] are not citations [1]",
      "a number that is too long [99999999999999999999] stays and [1] works",
      "ends with a space [1] ",
      "ends open [",
      "ends open [SOURCE 1",
      "ünïcödé ✓ [2] ✓",
      "line one\n\n[1] after a blank line\n");

  @Test
  void wholeTextAtOnceBehavesAsItAlwaysDid() {
    for (String text : EDGE_CASES)
      assertThat(CitationAnnotator.annotate(text, SOURCES)).as(text).isEqualTo(reference(text, SOURCES));
  }

  @Test
  void aMarkerSplitAnywhereIsRewrittenAsIfItHadArrivedWhole() {
    for (String text : EDGE_CASES) {
      String expected = reference(text, SOURCES);
      for (int cut = 0; cut <= text.length(); cut++)
        assertThat(streamed(atEveryCut(text, cut), SOURCES)).as("%s cut at %d", text, cut).isEqualTo(expected);
      assertThat(streamed(everyCharacter(text), SOURCES)).as("%s one character at a time", text).isEqualTo(expected);
    }
  }

  @Test
  void anyChunkingGivesTheBatchResult() {
    String[] atoms = {"word", " ", "  ", "\t", "\n", "[", "]", "[1]", "[12]", "[2", "SOURCE", "SOURCE ", "[SOURCE 1]", "[SOURCE ", "9", "99", ".", "é", "[3]"};
    var random = new Random(20260721L);
    for (int round = 0; round < 3000; round++) {
      var text = new StringBuilder();
      for (int i = random.nextInt(25); i >= 0; i--) text.append(atoms[random.nextInt(atoms.length)]);
      String whole = text.toString();
      var pieces = new ArrayList<String>();
      for (int at = 0; at < whole.length(); ) {
        int next = Math.min(whole.length(), at + 1 + random.nextInt(6));
        pieces.add(whole.substring(at, next));
        at = next;
      }
      assertThat(streamed(pieces, SOURCES)).as("text=%s pieces=%s", whole, pieces).isEqualTo(reference(whole, SOURCES));
    }
  }

  @Test
  void textThatCannotBeAMarkerIsNotHeldBack() {
    var annotator = new CitationAnnotator(SOURCES);

    assertThat(annotator.push("Hello world")).isEqualTo("Hello world");
    assertThat(annotator.push(" and more.\nNext line")).isEqualTo(" and more.\nNext line");
    // Only what could still become a marker waits for the next piece.
    assertThat(annotator.push(" and [")).isEqualTo(" and");
    assertThat(annotator.push("1] done")).isEqualTo("¹ done");
    assertThat(annotator.cited()).isTrue();
  }

  @Test
  void withNothingToLinkEverythingPassesThroughAtOnce() {
    var noSources = new CitationAnnotator(List.of());
    var onlyUnlinkable = new CitationAnnotator(List.of(source(3, "Local", "file:///etc/hosts")));

    assertThat(noSources.push("see [1] ")).isEqualTo("see [1] ");
    assertThat(onlyUnlinkable.push("see [3] [")).isEqualTo("see [3] [");
    assertThat(noSources.finish()).isEmpty();
    assertThat(onlyUnlinkable.cited()).isFalse();
  }

  @Test
  void theReferenceListFollowsTheTextAndKeepsTheCitationsOwnNumbers() {
    String text = CitationAnnotator.annotate("Kept [12] and [1].", SOURCES);

    assertThat(text).isEqualTo("""
        Kept¹² and¹.

        ---

        [1] [Retention policy](https://example.com/retention)
        [12] [Twelve](https://example.com/twelve)""");
  }

  @Test
  void aTurnThatEndsInToolCallsGetsNoReferenceList() {
    var annotator = new CitationAnnotator(SOURCES);
    String text = annotator.push("Reading the file [1] ") + annotator.finish(false);

    assertThat(text).isEqualTo("Reading the file¹ ");
    assertThat(annotator.cited()).isTrue();
  }

  @Test
  void aNumberTooLongToBeASourceIsPlainTextInsteadOfAnError() {
    assertThat(CitationAnnotator.annotate("see [123456789012] and [1]", SOURCES)).startsWith("see [123456789012] and¹");
  }

  @Test
  void blankAndMissingTextIsReturnedAsIs() {
    assertThat(CitationAnnotator.annotate(null, SOURCES)).isNull();
    assertThat(CitationAnnotator.annotate("  ", SOURCES)).isEqualTo("  ");
    assertThat(CitationAnnotator.annotate("[1]", null)).isEqualTo("[1]");
  }
}
