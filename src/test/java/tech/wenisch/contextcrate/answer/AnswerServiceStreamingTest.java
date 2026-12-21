package tech.wenisch.contextcrate.answer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider.Image;
import tech.wenisch.contextcrate.answer.AnswerGenerationProvider.ToolCompletion;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.domain.AuditLog;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.AuditLogRepository;
import tech.wenisch.contextcrate.repository.DocumentChunkRepository;

/**
 * When the answer may be shown while the model is still writing it: only if nothing has to see the whole text first. A client that
 * leaves mid-answer must stop the request to the model, and what was delivered is exactly what the result carries.
 */
class AnswerServiceStreamingTest {
  private static final Map<String, Object> CALL =
      Map.of("id", "call_1", "type", "function", "function", Map.of("name", "read_file", "arguments", "{}"));
  private static final List<Object> TOOLS = List.of(Map.of("type", "function", "function", Map.of("name", "read_file")));

  private final UUID crateId = UUID.randomUUID();
  private final AnswerGenerationProvider provider = mock(AnswerGenerationProvider.class);
  private final AnswerImageService imageService = mock(AnswerImageService.class);
  private final AuditLogRepository audits = mock(AuditLogRepository.class);
  private final Image diagram = new Image("image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G'}, 1);
  private final List<String> pieces = List.of("Backups ", "run ", "nightly ", "[1].");
  private AnswerService service;

  @BeforeEach
  void setUp() throws Exception {
    var properties = mock(ContextCrateProperties.class);
    when(properties.answering()).thenReturn(mock(ContextCrateProperties.Answering.class));
    doAnswer(i -> { pieces.forEach(((Consumer<String>) i.getArgument(1))); return null; }).when(provider).stream(any(), any());
    when(provider.complete(any())).thenReturn("yes");
    service = new AnswerService(mock(SearchIndex.class), mock(DocumentChunkRepository.class), provider, audits, properties,
        mock(RagSettingsService.class));
    service.setImages(imageService);
    when(imageService.imagesFor(any())).thenReturn(List.of());
  }

  private AnswerService.Prepared prepared(boolean verification, boolean sendImages, boolean includeImages) {
    var source = new AnswerService.Source(1, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "T", "https://example.test/a", 0, "s", 1f, "content");
    return new AnswerService.Prepared(crateId, "When do backups run?", List.of(), "hybrid", List.of(source), "alice", false, true, true,
        verification, "revise-once", List.of("q"), List.of(), 0, SystemPrompts.Layers.NONE, sendImages, includeImages);
  }

  private static AnswerService.ToolRequest tools(List<Map<String, Object>> conversation) {
    return new AnswerService.ToolRequest(conversation, TOOLS, "auto", true, null);
  }

  private static final Map<String, Object> ASK = Map.of("role", "user", "content", "Read a.txt");
  private static final Map<String, Object> RESULT = Map.of("role", "tool", "tool_call_id", "call_1", "content", "hello");

  // --- plain answers ------------------------------------------------------------------------------

  @Test
  void theTextIsHandedOverInOrderAsTheModelWritesIt() throws Exception {
    var live = new ArrayList<String>();
    // What the model has produced so far is visible to the sink while the model is still writing.
    doAnswer(i -> {
      var sink = (Consumer<String>) i.getArgument(1);
      sink.accept("Backups ");
      assertThat(live).containsExactly("Backups ");
      sink.accept("run nightly.");
      return null;
    }).when(provider).stream(any(), any());

    var result = service.generate(prepared(false, false, false), live::add);

    assertThat(live).containsExactly("Backups ", "run nightly.");
    assertThat(result.streamed()).isTrue();
    // The result still carries the whole text, for feedback, evaluation and the audit trail.
    assertThat(result.text()).isEqualTo("Backups run nightly.");
  }

  @Test
  void withoutAConsumerTheAnswerIsReturnedWholeAsBefore() throws Exception {
    var result = service.generate(prepared(false, false, false));

    assertThat(result.streamed()).isFalse();
    assertThat(result.text()).isEqualTo("Backups run nightly [1].");
  }

  @Test
  void aRequestToBeVerifiedIsNeverShownBeforeItWas() throws Exception {
    var live = new ArrayList<String>();

    var result = service.generate(prepared(true, false, false), live::add);

    assertThat(live).isEmpty();
    assertThat(result.streamed()).isFalse();
    assertThat(result.text()).isEqualTo("Backups run nightly [1].");
    verify(provider).complete(anyList());
  }

  @Test
  void aPictureTheModelMayPlaceIsSwappedInAfterwardsSoTheTextIsHeldBack() throws Exception {
    when(imageService.imagesFor(any())).thenReturn(List.of(diagram));
    var live = new ArrayList<String>();

    var result = service.generate(prepared(false, true, true), live::add);

    assertThat(live).isEmpty();
    assertThat(result.streamed()).isFalse();
  }

  @Test
  void picturesThatAreOnlyShownToTheModelDoNotHoldTheTextBack() throws Exception {
    when(imageService.imagesFor(any())).thenReturn(List.of(diagram));
    var live = new ArrayList<String>();

    var result = service.generate(prepared(false, true, false), live::add);

    assertThat(live).containsExactlyElementsOf(pieces);
    assertThat(result.streamed()).isTrue();
  }

  @Test
  void aModelWithoutVisionAnswersAgainWithoutThePicturesAndTheClientSeesOneAnswer() throws Exception {
    when(imageService.imagesFor(any())).thenReturn(List.of(diagram));
    var attempts = new ArrayList<Boolean>();
    doAnswer(i -> {
      boolean withPictures = ((List<AnswerGenerationProvider.Message>) i.getArgument(0)).stream().anyMatch(m -> !m.images().isEmpty());
      attempts.add(withPictures);
      if (withPictures) throw new IllegalStateException("this model has no vision");
      pieces.forEach(((Consumer<String>) i.getArgument(1)));
      return null;
    }).when(provider).stream(any(), any());
    var live = new ArrayList<String>();

    var result = service.generate(prepared(false, true, false), live::add);

    assertThat(attempts).containsExactly(true, false);
    assertThat(String.join("", live)).isEqualTo("Backups run nightly [1].");
    assertThat(result.streamed()).isTrue();
  }

  @Test
  void onceTextWasDeliveredAFailureIsNotRetriedBecauseThatWouldShowTheAnswerTwice() throws Exception {
    when(imageService.imagesFor(any())).thenReturn(List.of(diagram));
    doAnswer(i -> {
      ((Consumer<String>) i.getArgument(1)).accept("Backups ");
      throw new IllegalStateException("the model went away");
    }).when(provider).stream(any(), any());
    var live = new ArrayList<String>();

    assertThatThrownBy(() -> service.generate(prepared(false, true, false), live::add))
        .isInstanceOf(IllegalStateException.class).hasMessage("the model went away");

    assertThat(live).containsExactly("Backups ");
    verify(provider, times(1)).stream(any(), any());
  }

  @Test
  void aClientThatLeavesStopsTheAnswerAndIsNotAFailureOfIt() throws Exception {
    var seen = new ArrayList<String>();
    doAnswer(i -> {
      var sink = (Consumer<String>) i.getArgument(1);
      for (String piece : pieces) sink.accept(piece);
      return null;
    }).when(provider).stream(any(), any());
    Consumer<String> gone = piece -> {
      seen.add(piece);
      if (seen.size() == 2) throw new AnswerCancelledException();
    };

    assertThatThrownBy(() -> service.generate(prepared(false, false, false), gone)).isInstanceOf(AnswerCancelledException.class);

    // Nothing after the second piece was sent on, and the outcome is recorded as one that did not complete.
    assertThat(seen).containsExactly("Backups ", "run ");
    var audit = ArgumentCaptor.forClass(AuditLog.class);
    verify(audits).save(audit.capture());
    assertThat(audit.getValue().getDetails()).contains("success=false");
    verify(provider, never()).complete(anyList());
  }

  // --- turns of a client that brings tools ---------------------------------------------------------

  private void modelStreamsTool(String text, List<Object> fragments, List<Object> calls, String finish) throws Exception {
    when(provider.streamWithTools(anyList(), anyList(), anyList(), any(), any(), any(), any())).thenAnswer(i -> {
      if (text != null) ((Consumer<String>) i.getArgument(5)).accept(text);
      if (fragments != null) ((Consumer<List<Object>>) i.getArgument(6)).accept(fragments);
      return new ToolCompletion(text, calls, finish);
    });
  }

  @Test
  void aToolTurnWithoutVerificationIsHandedOverAsTheModelWritesIt() throws Exception {
    modelStreamsTool("Let me look. ", List.of(Map.of("index", 0)), List.of(CALL), "tool_calls");
    var text = new ArrayList<String>();
    var fragments = new ArrayList<List<Object>>();

    var turn = service.generateWithTools(prepared(false, false, false), tools(List.of(ASK)),
        new AnswerService.ToolSink(text::add, fragments::add));

    assertThat(text).containsExactly("Let me look. ");
    assertThat(fragments).containsExactly(List.of(Map.of("index", 0)));
    assertThat(turn.streamed()).isTrue();
    assertThat(turn.calledTools()).isTrue();
    assertThat(turn.result().text()).isEqualTo("Let me look. ");
    verify(provider, never()).completeWithTools(anyList(), anyList(), anyList(), any(), any());
  }

  @Test
  void aToolTurnThatMayBeVerifiedWaitsForTheWholeModelTurn() throws Exception {
    when(provider.completeWithTools(anyList(), anyList(), anyList(), any(), any()))
        .thenReturn(new ToolCompletion("Backups run nightly.", List.of(), "stop"));
    var text = new ArrayList<String>();

    var turn = service.generateWithTools(prepared(true, false, false), tools(List.of(ASK)),
        new AnswerService.ToolSink(text::add, f -> {}));

    assertThat(text).isEmpty();
    assertThat(turn.streamed()).isFalse();
    assertThat(turn.result().text()).isEqualTo("Backups run nightly.");
    verify(provider, never()).streamWithTools(anyList(), anyList(), anyList(), any(), any(), any(), any());
  }

  @Test
  void anAnswerThatFollowsAToolResultIsNeverVerifiedSoItIsHandedOverEvenWithVerificationOn() throws Exception {
    modelStreamsTool("The file says hello.", null, List.of(), "stop");
    var text = new ArrayList<String>();

    var turn = service.generateWithTools(prepared(true, false, false), tools(List.of(ASK, RESULT)),
        new AnswerService.ToolSink(text::add, f -> {}));

    assertThat(text).containsExactly("The file says hello.");
    assertThat(turn.streamed()).isTrue();
    verify(provider, never()).complete(anyList());
  }

  @Test
  void withoutASinkAToolTurnIsBufferedAsBefore() throws Exception {
    when(provider.completeWithTools(anyList(), anyList(), anyList(), any(), any()))
        .thenReturn(new ToolCompletion("Backups run nightly.", List.of(), "stop"));

    var turn = service.generateWithTools(prepared(false, false, false), tools(List.of(ASK)));

    assertThat(turn.streamed()).isFalse();
    verify(provider, never()).streamWithTools(anyList(), anyList(), anyList(), any(), any(), any(), any());
  }

  @Test
  void aClientThatLeavesDuringAToolTurnStopsTheRequestToTheModel() throws Exception {
    when(provider.streamWithTools(anyList(), anyList(), anyList(), any(), any(), any(), any())).thenAnswer(i -> {
      ((Consumer<String>) i.getArgument(5)).accept("Let me");
      throw new IllegalStateException("not reached: the sink above already ended the request");
    });
    Consumer<String> gone = piece -> { throw new AnswerCancelledException(); };

    assertThatThrownBy(() -> service.generateWithTools(prepared(false, false, false), tools(List.of(ASK)),
        new AnswerService.ToolSink(gone, f -> {}))).isInstanceOf(AnswerCancelledException.class);

    var audit = ArgumentCaptor.forClass(AuditLog.class);
    verify(audits).save(audit.capture());
    assertThat(audit.getValue().getDetails()).contains("success=false");
  }
}
