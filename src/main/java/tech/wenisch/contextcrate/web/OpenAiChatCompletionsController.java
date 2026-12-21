package tech.wenisch.contextcrate.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider;
import tech.wenisch.contextcrate.answer.AnswerService;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.answer.SystemPrompts;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.service.CrateAccessService;

/**
 * Exposes a crate as an OpenAI-compatible chat model, so any OpenAI client (Open WebUI, LiteLLM,
 * the OpenAI SDK) can retrieve from it with only a base URL and an API key.
 *
 * <p>The endpoint is deliberately per-crate rather than global. A crate carries its own answer
 * provider (enabled flag, base URL, model, key) through {@link RuntimeProviderSettings}, its own
 * RAG policy, and its own index, so the crate — not the {@code model} field — is the unit of
 * configuration. Clients point their base URL at {@code /api/v1/crates/{crateId}/v1} and the
 * request's {@code model} keeps its ordinary meaning: it is accepted, ignored, and the crate's
 * configured model is reported back in the response.
 *
 * <p>Sitting under {@code /api/v1/**} means the JSON 401/403 handling and CSRF exemption already
 * configured for the API apply unchanged.
 *
 * <p>A client that brings its own tools (an IDE agent, a chat UI with local MCP servers) is served only when the crate's
 * <em>Allow client tools</em> setting is on. The tools and the client's tool-call turns then go to the crate's answer
 * model next to the retrieved sources, and its {@code tool_calls} come back to the client, which runs them and calls
 * again. See {@link #toolCompletions}.
 */
@RestController
@RequestMapping("/api/v1/crates/{crateId}/v1")
public class OpenAiChatCompletionsController {
  /** Mirrors the strict-grounding short-circuit in {@link AnswerApiController}. */
  private static final String NO_ANSWER = AnswerService.NO_ANSWER;

  /**
   * Matches an inline citation marker, capturing any horizontal whitespace in front of it so a
   * superscript can be attached directly to the preceding word the way a footnote mark is.
   *
   * <p>The model is instructed to write {@code [n]} (AnswerService's {@code messages()}), but the
   * source delimiters it is shown in the prompt are {@code [SOURCE n] ... [END SOURCE n]}, so a
   * model that imitates that format instead is accepted too — exactly what the dashboard's own
   * citation renderer already tolerates.
   */
  private static final Pattern CITATION = Pattern.compile("([ \\t]*)\\[(?:SOURCE\\s+)?(\\d+)\\]");

  /**
   * Superscript digits 0-9, indexed by the digit itself. Note when editing that these do not come
   * from one contiguous Unicode range: 1, 2 and 3 are U+00B9/U+00B2/U+00B3 in Latin-1 Supplement for
   * historical reasons, while 0 and 4-9 are U+2070 and U+2074-U+2079 in Superscripts and Subscripts.
   * Arithmetic on a single base code point would therefore produce the wrong glyphs.
   */
  private static final char[] SUPERSCRIPT_DIGITS = {
    '⁰', '¹', '²', '³', '⁴',
    '⁵', '⁶', '⁷', '⁸', '⁹'
  };

  /** A Git source's URI is {@code git+<repository>@<40-hex-sha>/<path>}; unwrap it to the repository URL. */
  private static final Pattern GIT_SOURCE_URI = Pattern.compile("^git\\+(.+)@[0-9a-fA-F]{40}/.+$");

  private final AnswerService answers;
  private final CrateAccessService access;
  private final RuntimeProviderSettings settings;
  private final RagSettingsService ragSettings;
  /** Retrieval for an agent loop is done once per question, not once per tool round trip. */
  private final PreparedTurnCache turns = new PreparedTurnCache();

  private tech.wenisch.contextcrate.feedback.FeedbackService feedback;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setFeedback(tech.wenisch.contextcrate.feedback.FeedbackService feedback) { this.feedback = feedback; }

  public OpenAiChatCompletionsController(
      AnswerService answers,
      CrateAccessService access,
      RuntimeProviderSettings settings,
      RagSettingsService ragSettings) {
    this.answers = answers;
    this.access = access;
    this.settings = settings;
    this.ragSettings = ragSettings;
  }

  @PostMapping(path = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<?> chatCompletions(
      @PathVariable UUID crateId, @RequestBody ChatCompletionRequest request) throws Exception {
    access.require(crateId, CrateMember.Role.VIEWER);
    if (!answers.available(crateId))
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
          .body(error("Answer generation is not configured for this crate.", "server_error"));

    reject(request);
    if (hasTools(request)) {
      var rag = ragSettings.current(crateId);
      if (!rag.isAllowClientTools())
        throw new IllegalArgumentException(
            "tools are not supported by this crate; enable 'Allow client tools' in the crate's RAG settings");
      return toolCompletions(crateId, request, rag.isAllowClientHistory());
    }
    var prepared = answers.prepare(toAnswerRequest(crateId, request));
    String id = "chatcmpl-" + UUID.randomUUID();
    String model = configuredModel(crateId);
    // Built here: the streamed answer is produced on another thread, where the request is no longer available.
    String feedbackBase = feedback == null ? null : feedback.baseUrl();

    if (!Boolean.TRUE.equals(request.stream())) {
      String text = answerText(prepared, feedbackBase);
      return ResponseEntity.ok(completion(id, model, text, prepared));
    }

    var emitter = new SseEmitter(180_000L);
    CompletableFuture.runAsync(
        () -> {
          try (var ignoredCrate = tech.wenisch.contextcrate.config.CrateContext.use(crateId)) {
            // The role arrives first so a client can render the assistant turn before content.
            send(emitter, chunk(id, model, new Delta("assistant", null), null));
            String text = answerText(prepared, feedbackBase);
            send(emitter, chunk(id, model, new Delta(null, text), null));
            send(emitter, chunk(id, model, new Delta(null, null), "stop"));
            send(emitter, "[DONE]");
            emitter.complete();
          } catch (Exception e) {
            send(emitter, error("Answer generation failed", "server_error"));
            emitter.completeWithError(e);
          }
        });
    return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
  }

  /** The most of the last user message that is used as the retrieval question; the model still gets the message whole. */
  private static final int RETRIEVAL_TEXT_LIMIT = 8_000;

  /** A model turn as the client sees it: text (null when it only calls tools), the tool calls, and why the model stopped. */
  private record Turn(String text, List<Object> toolCalls, String finishReason) {}

  /**
   * One model turn for a client that brought its own tools.
   *
   * <p>Retrieval runs for the client's last question as usual (once per question, see {@link PreparedTurnCache}). The model then
   * gets the retrieved sources, the client's own conversation including its tool calls and their results, and the tool
   * definitions, and either answers or asks for tools. A request that ends in a tool result is how the client reports back, so
   * the loop is the client's: this endpoint holds no state between its calls.
   *
   * <p>Strict grounding's "no sources, no answer" shortcut does not apply here, since the model may still have a tool to call.
   */
  private ResponseEntity<?> toolCompletions(UUID crateId, ChatCompletionRequest request, boolean allowHistory)
      throws Exception {
    var answerRequest = toToolAnswerRequest(crateId, request, allowHistory, answers.maxHistoryMessages());
    var toolRequest = toToolRequest(request, allowHistory);
    var prepared = turns.getOrPrepare(crateId, actor(), answerRequest, () -> answers.prepare(answerRequest));
    String id = "chatcmpl-" + UUID.randomUUID();
    String model = configuredModel(crateId);
    // Built here: the streamed answer is produced on another thread, where the request is no longer available.
    String feedbackBase = feedback == null ? null : feedback.baseUrl();

    if (!Boolean.TRUE.equals(request.stream())) {
      Turn turn = toolTurn(prepared, toolRequest, feedbackBase);
      int prompt = estimateTokens(prepared);
      int completion = tokens(turn.text()) + turn.toolCalls().stream().mapToInt(c -> tokens(String.valueOf(c))).sum();
      return ResponseEntity.ok(
          new TurnCompletion(
              id,
              "chat.completion",
              Instant.now().getEpochSecond(),
              model,
              List.of(
                  new TurnChoice(
                      0,
                      new AssistantMessage("assistant", turn.text(), turn.toolCalls()),
                      turn.finishReason())),
              new Usage(prompt, completion, prompt + completion)));
    }

    var emitter = new SseEmitter(180_000L);
    CompletableFuture.runAsync(
        () -> {
          try (var ignoredCrate = tech.wenisch.contextcrate.config.CrateContext.use(crateId)) {
            send(emitter, chunk(id, model, new Delta("assistant", null), null));
            Turn turn = toolTurn(prepared, toolRequest, feedbackBase);
            if (turn.text() != null && !turn.text().isEmpty())
              send(emitter, chunk(id, model, new Delta(null, turn.text()), null));
            // Each call arrives whole in one delta; clients assemble calls by index, which this satisfies.
            for (int i = 0; i < turn.toolCalls().size(); i++) {
              var call = toolCallDelta(i, turn.toolCalls().get(i));
              if (call != null)
                send(emitter, chunk(id, model, new Delta(null, null, List.of(call)), null));
            }
            send(emitter, chunk(id, model, new Delta(null, null), turn.finishReason()));
            send(emitter, "[DONE]");
            emitter.complete();
          } catch (Exception e) {
            send(emitter, error(failureMessage(e), "server_error"));
            emitter.completeWithError(e);
          }
        });
    return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
  }

  /**
   * Calls the model once. A final answer gets citations and the rating link like any other; a turn that calls tools
   * passes the model's text through untouched, since there is no answer yet to cite or rate.
   */
  private Turn toolTurn(
      AnswerService.Prepared prepared, AnswerService.ToolRequest toolRequest, String feedbackBase)
      throws Exception {
    var turn = answers.generateWithTools(prepared, toolRequest);
    String text = turn.result().text();
    if (turn.calledTools())
      return new Turn(text == null || text.isBlank() ? null : text, turn.toolCalls(), "tool_calls");
    String finish =
        turn.finishReason() == null || "tool_calls".equals(turn.finishReason()) ? "stop" : turn.finishReason();
    if (text == null || text.isBlank()) return new Turn("", List.of(), finish);
    return new Turn(
        withRatingLink(prepared, text, annotateCitations(text, prepared.sources()), feedbackBase),
        List.of(),
        finish);
  }

  /** A tool call as a streaming delta: the call as the model made it, with its position in the turn. */
  private static Map<String, Object> toolCallDelta(int index, Object call) {
    if (!(call instanceof Map<?, ?> map)) return null;
    var delta = new LinkedHashMap<String, Object>();
    delta.put("index", index);
    for (var entry : map.entrySet()) delta.put(String.valueOf(entry.getKey()), entry.getValue());
    delta.putIfAbsent("type", "function");
    delta.put("index", index);
    return delta;
  }

  static boolean hasTools(ChatCompletionRequest request) {
    return request.tools() != null && !request.tools().isEmpty();
  }

  /**
   * The question and history retrieval works from. An agent's conversation is mostly not history: its tool calls and results
   * are for the model, not for finding sources. So history is only the turns that have text, cut to the configured number and
   * to the limit of one history message, and the question is the start of the last user message; an agent often appends
   * environment details of any length to it, which must not make the request fail.
   */
  static AnswerService.Request toToolAnswerRequest(
      UUID crateId, ChatCompletionRequest request, boolean allowHistory, int maxHistory) {
    List<ChatMessage> messages = request.messages() == null ? List.of() : request.messages();
    int last = lastUserIndex(messages);
    if (last < 0) throw new IllegalArgumentException("messages must contain a user message");
    List<AnswerService.HistoryMessage> history = new ArrayList<>();
    if (allowHistory)
      for (int i = 0; i < last; i++) {
        var message = messages.get(i);
        if (!"user".equals(message.role()) && !"assistant".equals(message.role())) continue;
        String text = message.text();
        // An assistant turn that only called tools has no text; there is nothing to retrieve from.
        if (text == null || text.isBlank()) continue;
        history.add(new AnswerService.HistoryMessage(message.role(), cut(text)));
      }
    if (history.size() > maxHistory)
      history = new ArrayList<>(history.subList(history.size() - Math.max(0, maxHistory), history.size()));
    return new AnswerService.Request(
        crateId, cut(messages.get(last).text()), null, null, null, null, history);
  }

  /**
   * The conversation the model is given: the client's own turns, verbatim — the assistant's {@code tool_calls} and the {@code
   * tool} results with their ids must reach the model intact, or it rejects the sequence. Without the crate's permission for
   * client history only the last user message and what follows it is passed on.
   *
   * <p>The client's {@code system} and {@code developer} messages do not take part in the conversation. Their text goes in as the
   * lowest-priority layer of ContextCrate's own system prompt, where it can explain how to use the tools but not override the
   * grounding rules.
   */
  static AnswerService.ToolRequest toToolRequest(ChatCompletionRequest request, boolean allowHistory) {
    List<ChatMessage> messages = request.messages() == null ? List.of() : request.messages();
    int last = lastUserIndex(messages);
    if (last < 0) throw new IllegalArgumentException("messages must contain a user message");
    List<String> instructions = new ArrayList<>();
    List<Map<String, Object>> conversation = new ArrayList<>();
    for (int i = 0; i < messages.size(); i++) {
      var message = messages.get(i);
      if ("system".equals(message.role()) || "developer".equals(message.role())) {
        String text = message.text();
        if (text != null && !text.isBlank()) instructions.add(text);
        continue;
      }
      if (!allowHistory && i < last) continue;
      if ("user".equals(message.role())
          || "assistant".equals(message.role())
          || "tool".equals(message.role())) conversation.add(wire(message));
    }
    return new AnswerService.ToolRequest(
        conversation,
        request.tools(),
        request.toolChoice(),
        request.parallelToolCalls(),
        SystemPrompts.clientInstructions(String.join("\n\n", instructions)));
  }

  /**
   * A message as the model gets it. Content given as typed parts is reduced to its text, as on the plain endpoint: forwarding
   * {@code image_url} parts would let any key that may query the crate make the crate's model fetch URLs of its choosing.
   */
  private static Map<String, Object> wire(ChatMessage message) {
    var out = new LinkedHashMap<String, Object>();
    out.put("role", message.role());
    out.put("content", message.content() instanceof List<?> ? message.text() : message.content());
    if (message.toolCalls() != null && !message.toolCalls().isEmpty())
      out.put("tool_calls", message.toolCalls());
    if (message.toolCallId() != null) out.put("tool_call_id", message.toolCallId());
    if (message.name() != null) out.put("name", message.name());
    return out;
  }

  private static String cut(String text) {
    return text == null || text.length() <= RETRIEVAL_TEXT_LIMIT ? text : text.substring(0, RETRIEVAL_TEXT_LIMIT);
  }

  private static String actor() {
    var authentication = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    return authentication == null ? "system" : authentication.getName();
  }

  /** The crate's single configured answer model, as an OpenAI model list. */
  @GetMapping("/models")
  public ModelList models(@PathVariable UUID crateId) {
    access.require(crateId, CrateMember.Role.VIEWER);
    String model = configuredModel(crateId);
    return new ModelList(
        "list",
        model == null || model.isBlank()
            ? List.of()
            : List.of(new Model(model, "model", Instant.now().getEpochSecond(), "contextcrate")));
  }

  /**
   * ContextCrate answers are generated in full before they can be returned — answer verification
   * needs the complete text — so a streamed response carries the whole answer in one content chunk
   * rather than token by token. This is the same shape the native answers API already delivers.
   *
   * <p>The assistant message is the answer with citations, and the pictures the model placed in it as Markdown images with
   * base64 data URLs (the form OpenAI-compatible chat clients render). Citations are annotated first, so the picture
   * data never passes through the citation rewriting.
   */
  private String answerText(AnswerService.Prepared prepared, String feedbackBase) throws Exception {
    if (prepared.strictGrounding() && !prepared.hasContext()) { answers.declined(prepared); return annotateCitations(NO_ANSWER, prepared.sources()); }
    var result = answers.generate(prepared);
    String text = result.embedImages(annotateCitations(result.textWithMarkers(), prepared.sources()));
    return withRatingLink(prepared, result.text(), text, feedbackBase);
  }

  /** Appends the rating link when answer feedback is on; {@code answer} is what the ticket records, {@code text} what the client gets. */
  private String withRatingLink(AnswerService.Prepared prepared, String answer, String text, String feedbackBase) {
    if (feedback == null) return text;
    var ticket = feedback.open(prepared, answer, tech.wenisch.contextcrate.domain.AnswerFeedback.Channel.OPENAI, feedbackBase);
    // No link without a base URL: a relative link would not work in the client.
    if (ticket.isEmpty() || ticket.get().url() == null) return text;
    return text + "\n\n<hr>\n\n<sub>Was this answer helpful? [Rate it](" + ticket.get().url() + ")</sub>";
  }

  private String configuredModel(UUID crateId) {
    return settings.publicAnswerModel(crateId);
  }

  /**
   * Turns each {@code [n]} citation marker whose number matches a known source into a Unicode
   * superscript ({@code ¹}) attached to the preceding word, and appends a reference list of the
   * cited sources after a horizontal rule.
   *
   * <p>The OpenAI schema has no field for a source list, so the citation has to travel inside the
   * message text. Superscript digits are real characters rather than {@code <sup>} markup on
   * purpose: the response is a plain string, and how it is displayed is entirely the client's
   * choice. Markup only renders where the client happens to support it, and an HTML tag that a
   * client strips or does not interpret would leave literal {@code <sup>[1]</sup>} noise in the
   * text — worse than no formatting at all. A superscript character displays as a superscript
   * everywhere, including in clients that render nothing at all.
   *
   * <p>The reference list still uses Markdown links, where the failure mode is benign: a client
   * that does not render Markdown shows the title and URL as readable text.
   *
   * <p>Links are built from ContextCrate's own known source URIs, never from anything the model
   * wrote, so a citation cannot point somewhere the model hallucinated. A marker whose number does
   * not match any source, or whose source URI is not a plain http(s) link (an unresolvable Git
   * commit reference, for instance), is left as plain {@code [n]} text and does not appear in the
   * reference list — there is nothing accurate to point it at.
   *
   * <p>Reference list entries keep the citation's own number rather than renumbering sequentially:
   * if citations 1 and 3 were used but not 2, the list reads {@code [1] ...} then {@code [3] ...}, so
   * a marker in the body always matches the same number in the list. (A Markdown ordered list would
   * silently renumber non-consecutive items, which is why this is a plain bracketed list instead.)
   */
  private static String annotateCitations(String text, List<AnswerService.Source> sources) {
    if (text == null || text.isBlank() || sources.isEmpty()) return text;
    Map<Integer, AnswerService.Source> linkable = new HashMap<>();
    for (var source : sources)
      if (sourceLink(source.sourceUri()) != null) linkable.put(source.citation(), source);
    if (linkable.isEmpty()) return text;

    Matcher matcher = CITATION.matcher(text);
    StringBuilder body = new StringBuilder();
    var used = new java.util.TreeSet<Integer>();
    while (matcher.find()) {
      int n = Integer.parseInt(matcher.group(2));
      if (!linkable.containsKey(n)) {
        matcher.appendReplacement(body, Matcher.quoteReplacement(matcher.group()));
        continue;
      }
      used.add(n);
      // A footnote mark sits against the word it belongs to, so drop the space the model wrote
      // before the marker — unless the marker opens a line, where that space is indentation.
      boolean opensLine = matcher.start() == 0 || text.charAt(matcher.start() - 1) == '\n';
      matcher.appendReplacement(
          body, Matcher.quoteReplacement((opensLine ? matcher.group(1) : "") + superscript(n)));
    }
    matcher.appendTail(body);
    if (used.isEmpty()) return body.toString();

    body.append("\n\n---\n\n");
    for (int n : used) {
      var source = linkable.get(n);
      String label = source.title() == null || source.title().isBlank()
          ? sourceLink(source.sourceUri())
          : source.title();
      body.append("[").append(n).append("] [").append(label).append("](")
          .append(sourceLink(source.sourceUri())).append(")\n");
    }
    return body.toString().stripTrailing();
  }

  /** Renders a citation number with superscript digits, so 12 becomes {@code ¹²}. */
  private static String superscript(int number) {
    StringBuilder rendered = new StringBuilder();
    for (char digit : Integer.toString(number).toCharArray())
      rendered.append(SUPERSCRIPT_DIGITS[digit - '0']);
    return rendered.toString();
  }

  /** Mirrors the dashboard's sourceLink(): unwraps a Git source URI and rejects non-http(s) links. */
  private static String sourceLink(String sourceUri) {
    if (sourceUri == null) return null;
    return tech.wenisch.contextcrate.util.GitWebLinks.viewUrl(sourceUri);
  }

  /**
   * Refuses only what would mislead a client if silently accepted. Sampling parameters
   * ({@code temperature}, {@code max_tokens}, {@code top_p}) are ignored instead: they are crate
   * and deployment level provider configuration here, not per-request knobs. {@code tools} are
   * decided by the crate's setting, not here.
   */
  private static void reject(ChatCompletionRequest request) {
    if (request.n() != null && request.n() != 1)
      throw new IllegalArgumentException("n must be 1; ContextCrate returns a single answer");
    if (request.functions() != null && !request.functions().isEmpty())
      throw new IllegalArgumentException("functions (legacy function calling) are not supported; send tools instead");
    String format =
        request.responseFormat() == null ? null : String.valueOf(request.responseFormat().get("type"));
    if (format != null && !"text".equals(format) && !"null".equals(format))
      throw new IllegalArgumentException("response_format " + format + " is not supported");
  }

  /**
   * Maps an OpenAI conversation onto a ContextCrate question plus history.
   *
   * <p>Client system messages are dropped rather than rejected. ContextCrate builds its own system
   * prompt and treats retrieved sources and history as untrusted data that must never be read as
   * instructions; honouring a client system message would undo that. Dropping keeps the many
   * clients working that attach a boilerplate "You are a helpful assistant" by default.
   *
   * <p>Retrieval mode, source count and the rest are left null so the crate's own RAG settings
   * apply, exactly as when they are omitted on the native answers API.
   */
  private static AnswerService.Request toAnswerRequest(UUID crateId, ChatCompletionRequest request) {
    List<ChatMessage> conversation =
        (request.messages() == null ? List.<ChatMessage>of() : request.messages())
            .stream().filter(m -> "user".equals(m.role()) || "assistant".equals(m.role())).toList();
    int last = lastUserIndex(conversation);
    if (last < 0) throw new IllegalArgumentException("messages must contain a user message");

    List<AnswerService.HistoryMessage> history = new ArrayList<>();
    for (int i = 0; i < last; i++)
      history.add(
          new AnswerService.HistoryMessage(
              conversation.get(i).role(), conversation.get(i).text()));
    return new AnswerService.Request(
        crateId, conversation.get(last).text(), null, null, null, null, history);
  }

  private static int lastUserIndex(List<ChatMessage> conversation) {
    for (int i = conversation.size() - 1; i >= 0; i--)
      if ("user".equals(conversation.get(i).role())) return i;
    return -1;
  }

  private static ChatCompletion completion(
      String id, String model, String text, AnswerService.Prepared prepared) {
    int prompt = estimateTokens(prepared);
    int completion = tokens(text);
    return new ChatCompletion(
        id,
        "chat.completion",
        Instant.now().getEpochSecond(),
        model,
        List.of(new Choice(0, new ChatMessage("assistant", text), "stop")),
        new Usage(prompt, completion, prompt + completion));
  }

  private static ChatCompletionChunk chunk(
      String id, String model, Delta delta, String finishReason) {
    return new ChatCompletionChunk(
        id,
        "chat.completion.chunk",
        Instant.now().getEpochSecond(),
        model,
        List.of(new ChunkChoice(0, delta, finishReason)));
  }

  /** Usage is reported as a rough estimate rather than omitted; clients read it unguarded. */
  private static int estimateTokens(AnswerService.Prepared prepared) {
    int characters = prepared.question().length();
    for (var message : prepared.history()) characters += message.content().length();
    for (var source : prepared.sources()) characters += source.content().length();
    return characters / 4;
  }

  private static int tokens(String text) {
    return text == null ? 0 : text.length() / 4;
  }

  /** OpenAI streams bare {@code data:} frames with no event name, unlike the native answers API. */
  private static void send(SseEmitter emitter, Object payload) {
    try {
      emitter.send(SseEmitter.event().data(payload));
    } catch (Exception ignored) {
      // The client hung up; the emitter is already finished.
    }
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<ErrorResponse> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest()
        .body(error(e.getMessage() == null ? "Invalid request" : e.getMessage(), "invalid_request_error"));
  }

  /** The crate's answer model refused a tool request: say so, so it is not mistaken for a fault in ContextCrate. */
  @ExceptionHandler(AnswerGenerationProvider.ProviderHttpException.class)
  ResponseEntity<ErrorResponse> answerModelRefused(AnswerGenerationProvider.ProviderHttpException e) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(error(failureMessage(e), "server_error"));
  }

  private static String failureMessage(Exception e) {
    if (!(e instanceof AnswerGenerationProvider.ProviderHttpException refused)) return "Answer generation failed";
    int status = refused.status();
    return status == 400 || status == 404 || status == 422
        ? "The crate's answer model rejected the request (HTTP " + status + "); check that it supports tool calling."
        : "The crate's answer model returned an error (HTTP " + status + ").";
  }

  private static ErrorResponse error(String message, String type) {
    return new ErrorResponse(new ErrorBody(message, type, null, null));
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record ChatCompletionRequest(
      String model,
      List<ChatMessage> messages,
      Boolean stream,
      Integer n,
      List<Object> tools,
      List<Object> functions,
      @JsonProperty("response_format") Map<String, Object> responseFormat,
      @JsonProperty("tool_choice") Object toolChoice,
      @JsonProperty("parallel_tool_calls") Boolean parallelToolCalls) {
    public ChatCompletionRequest(
        String model,
        List<ChatMessage> messages,
        Boolean stream,
        Integer n,
        List<Object> tools,
        List<Object> functions,
        Map<String, Object> responseFormat) {
      this(model, messages, stream, n, tools, functions, responseFormat, null, null);
    }
  }

  /**
   * {@code content} is typed loosely because the OpenAI schema allows either a string or an array
   * of typed parts, and clients send both. {@link #text()} flattens either into plain text.
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ChatMessage(
      String role,
      Object content,
      @JsonProperty("tool_calls") List<Object> toolCalls,
      @JsonProperty("tool_call_id") String toolCallId,
      String name) {
    public ChatMessage(String role, Object content) {
      this(role, content, null, null, null);
    }

    public String text() {
      if (content instanceof String value) return value;
      if (content instanceof List<?> parts) {
        var text = new StringBuilder();
        for (Object part : parts)
          if (part instanceof Map<?, ?> map && "text".equals(map.get("type")))
            text.append(map.get("text"));
        return text.toString();
      }
      return content == null ? "" : String.valueOf(content);
    }
  }

  public record ChatCompletion(
      String id, String object, long created, String model, List<Choice> choices, Usage usage) {}

  public record Choice(
      int index, ChatMessage message, @JsonProperty("finish_reason") String finishReason) {}

  public record Usage(
      @JsonProperty("prompt_tokens") int promptTokens,
      @JsonProperty("completion_tokens") int completionTokens,
      @JsonProperty("total_tokens") int totalTokens) {}

  public record ChatCompletionChunk(
      String id, String object, long created, String model, List<ChunkChoice> choices) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ChunkChoice(
      int index, Delta delta, @JsonProperty("finish_reason") String finishReason) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Delta(String role, String content, @JsonProperty("tool_calls") List<Object> toolCalls) {
    public Delta(String role, String content) {
      this(role, content, null);
    }
  }

  /** The assistant's message in a tool-capable response: {@code content} is present even when null, as OpenAI sends it with tool calls. */
  public record AssistantMessage(
      String role,
      String content,
      @JsonProperty("tool_calls") @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Object> toolCalls) {}

  public record TurnChoice(
      int index, AssistantMessage message, @JsonProperty("finish_reason") String finishReason) {}

  public record TurnCompletion(
      String id, String object, long created, String model, List<TurnChoice> choices, Usage usage) {}

  public record ModelList(String object, List<Model> data) {}

  public record Model(
      String id, String object, long created, @JsonProperty("owned_by") String ownedBy) {}

  public record ErrorResponse(ErrorBody error) {}

  public record ErrorBody(String message, String type, String param, String code) {}
}
