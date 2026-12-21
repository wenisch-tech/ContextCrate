package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tech.wenisch.contextcrate.answer.AnswerService;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.RagSettings;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.web.OpenAiChatCompletionsController.ChatCompletionRequest;
import tech.wenisch.contextcrate.web.OpenAiChatCompletionsController.ChatMessage;

/**
 * A client that brings its own tools (an IDE agent, a chat UI with local MCP servers): what the crate must allow, what of the
 * client's conversation reaches the model, and what the client gets back. Over HTTP, including streaming, see
 * {@link OpenAiChatCompletionsApiTest}.
 */
class OpenAiChatCompletionsToolsTest {
  private static final List<Object> TOOLS =
      List.of(Map.of("type", "function", "function", Map.of("name", "read_file")));
  private static final Map<String, Object> CALL =
      Map.of("id", "call_1", "type", "function", "function", Map.of("name", "read_file", "arguments", "{\"path\":\"a.txt\"}"));

  private final UUID crateId = UUID.randomUUID();
  private final AnswerService answers = mock(AnswerService.class);
  private final CrateAccessService access = mock(CrateAccessService.class);
  private final RuntimeProviderSettings settings = mock(RuntimeProviderSettings.class);
  private final RagSettingsService ragSettings = mock(RagSettingsService.class);
  private final OpenAiChatCompletionsController controller =
      new OpenAiChatCompletionsController(answers, access, settings, ragSettings);

  @BeforeEach
  void setUp() throws Exception {
    when(answers.available(crateId)).thenReturn(true);
    when(answers.maxHistoryMessages()).thenReturn(4);
    when(settings.publicAnswerModel(crateId)).thenReturn("the-model");
    when(answers.prepare(any())).thenReturn(prepared(false, List.of()));
    allowTools(true, true);
    turnReplies("Final answer.", List.of(), "stop");
  }

  private void allowTools(boolean tools, boolean history) {
    var rag = new RagSettings(crateId, false, history, true, true, false, false, "revise-once", "lexical", 8);
    rag.updateAllowClientTools(tools);
    when(ragSettings.current(crateId)).thenReturn(rag);
  }

  private AnswerService.Prepared prepared(boolean strict, List<AnswerService.Source> sources) {
    return new AnswerService.Prepared(crateId, "q", List.of(), "lexical", sources, "actor", strict, true, true, false, "revise-once");
  }

  private void turnReplies(String text, List<Object> calls, String finish) throws Exception {
    when(answers.generateWithTools(any(), any()))
        .thenReturn(new AnswerService.ToolResult(new AnswerService.Result(text, null), calls, finish));
  }

  private static ChatCompletionRequest request(List<ChatMessage> messages) {
    return new ChatCompletionRequest("ignored", messages, false, null, TOOLS, null, null, "auto", false);
  }

  private static ChatCompletionRequest request(ChatMessage... messages) {
    return request(List.of(messages));
  }

  private static ChatMessage toolCallTurn() {
    return new ChatMessage("assistant", null, List.of(CALL), null, null);
  }

  private static ChatMessage toolResult(String text) {
    return new ChatMessage("tool", text, null, "call_1", null);
  }

  private AnswerService.ToolRequest sentToTheModel() throws Exception {
    var captor = ArgumentCaptor.forClass(AnswerService.ToolRequest.class);
    verify(answers).generateWithTools(any(), captor.capture());
    return captor.getValue();
  }

  private AnswerService.Request retrievedFor() throws Exception {
    var captor = ArgumentCaptor.forClass(AnswerService.Request.class);
    verify(answers).prepare(captor.capture());
    return captor.getValue();
  }

  // --- the crate's switch ----------------------------------------------------------------------------------------

  @Test
  void toolsAreRefusedUnlessTheCrateAllowsThem() throws Exception {
    allowTools(false, true);

    assertThatThrownBy(() -> controller.chatCompletions(crateId, request(new ChatMessage("user", "q"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Allow client tools");
    verify(answers, never()).generateWithTools(any(), any());
    verify(answers, never()).prepare(any());
  }

  @Test
  void anEmptyToolsListIsNotATurnWithTools() throws Exception {
    allowTools(false, true);
    when(answers.generate(any())).thenReturn(new AnswerService.Result("plain", null));

    // Several clients always send "tools": [] when they have none.
    var response = controller.chatCompletions(crateId, new ChatCompletionRequest("m",
        List.of(new ChatMessage("user", "q")), false, null, List.of(), null, null));

    assertThat(response.getStatusCode().value()).isEqualTo(200);
    verify(answers, never()).generateWithTools(any(), any());
  }

  @Test
  void aRequestWithoutToolsKeepsTheOrdinaryPathWhateverTheSetting() throws Exception {
    when(answers.generate(any())).thenReturn(new AnswerService.Result("plain", null));

    controller.chatCompletions(crateId, new ChatCompletionRequest("m", List.of(new ChatMessage("user", "q")), false, null, null, null, null));

    verify(answers, never()).generateWithTools(any(), any());
  }

  // --- the response -------------------------------------------------------------------------------------------------

  @Test
  void aToolCallIsReturnedWithFinishReasonToolCallsAndNoText() throws Exception {
    turnReplies(null, List.of(CALL), "tool_calls");

    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "Read a.txt")));

    var completion = (OpenAiChatCompletionsController.TurnCompletion) response.getBody();
    var choice = completion.choices().get(0);
    assertThat(choice.finishReason()).isEqualTo("tool_calls");
    assertThat(choice.message().role()).isEqualTo("assistant");
    assertThat(choice.message().content()).isNull();
    assertThat(choice.message().toolCalls()).containsExactly(CALL);
    assertThat(completion.model()).isEqualTo("the-model");
  }

  @Test
  void aToolCallTurnLeavesTheModelsTextAloneAndNeverAnnotatesCitations() throws Exception {
    var source = new AnswerService.Source(1, UUID.randomUUID(), UUID.randomUUID(), null, "t", "https://docs.example.com/x", 1, "s", 1f, "c");
    when(answers.prepare(any())).thenReturn(prepared(false, List.of(source)));
    turnReplies("Checking [1] first.", List.of(CALL), "tool_calls");

    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "q")));

    var message = ((OpenAiChatCompletionsController.TurnCompletion) response.getBody()).choices().get(0).message();
    assertThat(message.content()).isEqualTo("Checking [1] first.");
  }

  @Test
  void aFinalAnswerGetsCitationsLikeAnyOtherAnswer() throws Exception {
    var source = new AnswerService.Source(1, UUID.randomUUID(), UUID.randomUUID(), null, "Backups", "https://docs.example.com/backups", 1, "s", 1f, "c");
    when(answers.prepare(any())).thenReturn(prepared(false, List.of(source)));
    turnReplies("Backups run nightly [1].", List.of(), "stop");

    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "When do backups run?")));

    var choice = ((OpenAiChatCompletionsController.TurnCompletion) response.getBody()).choices().get(0);
    assertThat(choice.finishReason()).isEqualTo("stop");
    assertThat(choice.message().toolCalls()).isEmpty();
    assertThat(choice.message().content()).isEqualTo("""
        Backups run nightly¹.

        ---

        [1] [Backups](https://docs.example.com/backups)""");
  }

  @Test
  void aModelThatSaysToolCallsWithoutCallingAnyIsReportedAsStop() throws Exception {
    turnReplies("Nothing to call.", List.of(), "tool_calls");

    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "q")));

    assertThat(((OpenAiChatCompletionsController.TurnCompletion) response.getBody()).choices().get(0).finishReason())
        .isEqualTo("stop");
  }

  @Test
  void aTruncatedAnswerKeepsItsLengthFinishReason() throws Exception {
    turnReplies("Cut off", List.of(), "length");

    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "q")));

    assertThat(((OpenAiChatCompletionsController.TurnCompletion) response.getBody()).choices().get(0).finishReason())
        .isEqualTo("length");
  }

  @Test
  void strictGroundingWithoutSourcesStillLetsTheModelCallATool() throws Exception {
    when(answers.prepare(any())).thenReturn(prepared(true, List.of()));
    turnReplies(null, List.of(CALL), "tool_calls");

    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "Read a.txt")));

    var choice = ((OpenAiChatCompletionsController.TurnCompletion) response.getBody()).choices().get(0);
    assertThat(choice.finishReason()).isEqualTo("tool_calls");
    verify(answers, never()).declined(any());
  }

  // --- what the model is given ----------------------------------------------------------------------------------------

  @Test
  void theToolDefinitionsAndOptionsAreForwarded() throws Exception {
    controller.chatCompletions(crateId, request(new ChatMessage("user", "q")));

    var sent = sentToTheModel();
    assertThat(sent.tools()).isEqualTo(TOOLS);
    assertThat(sent.toolChoice()).isEqualTo("auto");
    assertThat(sent.parallelToolCalls()).isFalse();
  }

  @Test
  void theToolRoundTripReachesTheModelIntactWithItsIds() throws Exception {
    controller.chatCompletions(crateId, request(
        new ChatMessage("user", "Read a.txt"), toolCallTurn(), toolResult("hello")));

    var conversation = sentToTheModel().conversation();
    assertThat(conversation).extracting(m -> m.get("role")).containsExactly("user", "assistant", "tool");
    assertThat(conversation.get(1)).containsEntry("tool_calls", List.of(CALL)).containsEntry("content", null);
    assertThat(conversation.get(2)).containsEntry("tool_call_id", "call_1").containsEntry("content", "hello");
    assertThat(sentToTheModel().hasToolResults()).isTrue();
  }

  /** A client key must not be able to make the crate's model fetch URLs; the plain endpoint already drops such parts. */
  @Test
  void contentPartsAreReducedToTextSoPicturesAreNotForwarded() throws Exception {
    controller.chatCompletions(crateId, request(new ChatMessage("user", List.of(
        Map.of("type", "text", "text", "What is in "),
        Map.of("type", "image_url", "image_url", Map.of("url", "http://internal.example/secret.png")),
        Map.of("type", "text", "text", "this?")))));

    assertThat(sentToTheModel().conversation().get(0)).containsEntry("content", "What is in this?");
  }

  @Test
  void retrievalWorksFromTheUsersQuestionNotFromToolTraffic() throws Exception {
    controller.chatCompletions(crateId, request(
        new ChatMessage("user", "Earlier question"),
        new ChatMessage("assistant", "Earlier answer"),
        new ChatMessage("user", "Read a.txt and summarize"),
        toolCallTurn(),
        toolResult("hello")));

    var retrieval = retrievedFor();
    assertThat(retrieval.question()).isEqualTo("Read a.txt and summarize");
    assertThat(retrieval.history()).containsExactly(
        new AnswerService.HistoryMessage("user", "Earlier question"),
        new AnswerService.HistoryMessage("assistant", "Earlier answer"));
  }

  @Test
  void anAssistantTurnThatOnlyCalledToolsIsNotHistoryForRetrieval() throws Exception {
    var retrieval = OpenAiChatCompletionsController.toToolAnswerRequest(crateId, request(
        new ChatMessage("user", "one"), toolCallTurn(), toolResult("r"),
        new ChatMessage("assistant", "two"), new ChatMessage("user", "three")), true, 10);

    assertThat(retrieval.history()).containsExactly(
        new AnswerService.HistoryMessage("user", "one"), new AnswerService.HistoryMessage("assistant", "two"));
  }

  /** An agent's conversation is long; the usual "too much history" refusal would make every long session fail. */
  @Test
  void aLongConversationIsCutToTheNewestHistoryInsteadOfRefused() {
    var messages = new java.util.ArrayList<ChatMessage>();
    for (int i = 0; i < 10; i++) messages.add(new ChatMessage(i % 2 == 0 ? "user" : "assistant", "turn " + i));
    messages.add(new ChatMessage("user", "latest"));

    var retrieval = OpenAiChatCompletionsController.toToolAnswerRequest(crateId, request(messages), true, 4);

    assertThat(retrieval.history()).extracting(AnswerService.HistoryMessage::content)
        .containsExactly("turn 6", "turn 7", "turn 8", "turn 9");
    assertThat(retrieval.question()).isEqualTo("latest");
  }

  /** IDE agents append their environment details, of any size, to the user message. */
  @Test
  void aHugeUserMessageStillRetrievesFromItsStartWhileTheModelGetsItWhole() throws Exception {
    String task = "<task>fix the build</task>";
    String huge = task + "x".repeat(50_000);

    controller.chatCompletions(crateId, request(new ChatMessage("user", huge)));

    assertThat(retrievedFor().question()).hasSize(8_000).startsWith(task);
    assertThat(sentToTheModel().conversation().get(0).get("content")).isEqualTo(huge);
  }

  @Test
  void withoutPermissionForClientHistoryOnlyTheCurrentRoundTripIsPassedOn() throws Exception {
    allowTools(true, false);

    controller.chatCompletions(crateId, request(
        new ChatMessage("user", "Earlier question"),
        new ChatMessage("assistant", "Earlier answer"),
        new ChatMessage("user", "Read a.txt"),
        toolCallTurn(),
        toolResult("hello")));

    assertThat(retrievedFor().history()).isEmpty();
    assertThat(sentToTheModel().conversation()).extracting(m -> m.get("role")).containsExactly("user", "assistant", "tool");
    assertThat(sentToTheModel().conversation().get(0)).containsEntry("content", "Read a.txt");
  }

  @Test
  void theClientsSystemMessagesBecomeInstructionsNotConversation() throws Exception {
    controller.chatCompletions(crateId, request(
        new ChatMessage("system", "You are Cline. Use read_file."),
        new ChatMessage("developer", "Prefer small edits."),
        new ChatMessage("user", "q")));

    var sent = sentToTheModel();
    assertThat(sent.clientInstructions()).isEqualTo("You are Cline. Use read_file.\n\nPrefer small edits.");
    assertThat(sent.conversation()).extracting(m -> m.get("role")).containsExactly("user");
  }

  @Test
  void aRequestWithoutSystemMessagesHasNoClientInstructions() throws Exception {
    controller.chatCompletions(crateId, request(new ChatMessage("user", "q")));

    assertThat(sentToTheModel().clientInstructions()).isNull();
  }

  @Test
  void anEnormousSystemMessageIsCutNotRefused() {
    var toolRequest = OpenAiChatCompletionsController.toToolRequest(request(
        new ChatMessage("system", "s".repeat(300_000)), new ChatMessage("user", "q")), true);

    assertThat(toolRequest.clientInstructions()).hasSize(200_000 + "\n[truncated]".length()).endsWith("[truncated]");
  }

  @Test
  void aConversationWithoutAUserMessageIsStillRejected() {
    assertThatThrownBy(() -> controller.chatCompletions(crateId, request(new ChatMessage("assistant", "hi"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("user message");
  }

  // --- retrieval across an agent loop ---------------------------------------------------------------------------------

  @Test
  void retrievalRunsOncePerQuestionAcrossTheRoundTripsOfAnAgentLoop() throws Exception {
    var first = request(new ChatMessage("system", "agent"), new ChatMessage("user", "Read a.txt"));
    var second = request(new ChatMessage("system", "agent"), new ChatMessage("user", "Read a.txt"), toolCallTurn(), toolResult("hello"));

    controller.chatCompletions(crateId, first);
    controller.chatCompletions(crateId, second);

    verify(answers, times(1)).prepare(any());
    verify(answers, times(2)).generateWithTools(any(), any());
  }

  @Test
  void aDifferentQuestionRetrievesAgain() throws Exception {
    controller.chatCompletions(crateId, request(new ChatMessage("user", "one")));
    controller.chatCompletions(crateId, request(new ChatMessage("user", "two")));

    verify(answers, times(2)).prepare(any());
  }

  @Test
  void theResponseJsonOfAToolCallMatchesWhatOpenAiClientsParse() throws Exception {
    turnReplies(null, List.of(CALL), "tool_calls");
    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "Read a.txt")));

    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var json = mapper.readTree(mapper.writeValueAsString(response.getBody()));

    var message = json.get("choices").get(0).get("message");
    assertThat(json.get("object").asString()).isEqualTo("chat.completion");
    assertThat(message.has("content")).isTrue();
    assertThat(message.get("content").isNull()).isTrue();
    assertThat(message.get("tool_calls").get(0).get("id").asString()).isEqualTo("call_1");
    assertThat(message.get("tool_calls").get(0).get("function").get("name").asString()).isEqualTo("read_file");
    assertThat(json.get("choices").get(0).get("finish_reason").asString()).isEqualTo("tool_calls");
  }

  @Test
  void aPlainAnswerHasNoToolCallsFieldAtAll() throws Exception {
    var response = controller.chatCompletions(crateId, request(new ChatMessage("user", "q")));

    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var message = mapper.readTree(mapper.writeValueAsString(response.getBody())).get("choices").get(0).get("message");

    assertThat(message.has("tool_calls")).isFalse();
    assertThat(message.get("content").asString()).isEqualTo("Final answer.");
  }
}
