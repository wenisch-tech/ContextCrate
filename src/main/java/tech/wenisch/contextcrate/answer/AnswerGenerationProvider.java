package tech.wenisch.contextcrate.answer;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public interface AnswerGenerationProvider {
  boolean available();
  String model();
  String complete(List<Message> messages) throws Exception;
  default String complete(List<Message> messages, double temperature) throws Exception { return complete(messages); }
  /** Like {@link #complete(List, double)} with an explicit output-token limit; providers that cannot set one ignore it. */
  default String complete(List<Message> messages, double temperature, int maxOutputTokens) throws Exception { return complete(messages, temperature); }
  void stream(List<Message> messages, Consumer<String> delta) throws Exception;
  /**
   * One non-streamed completion in which the model may call the client's tools. {@code leading} are the messages ContextCrate built
   * (system prompt, retrieved sources); {@code conversation} are the client's own turns as OpenAI wire messages, passed on as they
   * came (assistant {@code tool_calls}, {@code tool} results with their ids). Providers that cannot do tool calling keep the default.
   */
  default ToolCompletion completeWithTools(List<Message> leading, List<Map<String, Object>> conversation, List<Object> tools, Object toolChoice, Boolean parallelToolCalls) throws Exception {
    throw new UnsupportedOperationException("This answer provider does not support tool calling");
  }

  /**
   * Like {@link #completeWithTools}, but the reply is read as it is generated. Each piece of text goes to {@code text} and each
   * {@code tool_calls} fragment, exactly as the model sent it (clients assemble calls by their {@code index}), to
   * {@code toolCallDeltas}; the returned completion holds the assembled whole. A consumer may throw
   * {@link AnswerCancelledException} to stop the request to the model.
   */
  default ToolCompletion streamWithTools(List<Message> leading, List<Map<String, Object>> conversation, List<Object> tools, Object toolChoice, Boolean parallelToolCalls,
      Consumer<String> text, Consumer<List<Object>> toolCallDeltas) throws Exception {
    throw new UnsupportedOperationException("This answer provider does not support tool calling");
  }

  /** The model's reply to {@link #completeWithTools}: text (possibly null when it only calls tools), the tool calls as received, and why it stopped. */
  record ToolCompletion(String content, List<Object> toolCalls, String finishReason) {
    public ToolCompletion { toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls); }
  }

  /** The answer provider replied with an HTTP error; {@code status} lets callers tell a refused request (4xx) from an outage (5xx). */
  class ProviderHttpException extends IllegalStateException {
    private final int status;
    public ProviderHttpException(int status) { super("Answer provider returned HTTP " + status); this.status = status; }
    public int status() { return status; }
  }
  /**
   * One chat message. {@code images} are attached to the message as base64 {@code image_url} parts of an OpenAI-compatible
   * request; without images the content stays a plain string. Only the main answer request and its verification carry images.
   */
  record Message(String role, String content, List<Image> images) {
    public Message { images = images == null ? List.of() : List.copyOf(images); }
    public Message(String role, String content) { this(role, content, List.of()); }
    public Message withImages(List<Image> value) { return new Message(role, content, value); }
  }

  /** A picture to show the model: its MIME type (image/png, image/jpeg, image/gif or image/webp), the bytes, and the source it belongs to (0 = none). */
  record Image(String mime, byte[] data, int citation) {
    public Image(String mime, byte[] data) { this(mime, data, 0); }
    @Override public String toString() { return "Image[" + mime + ", " + (data == null ? 0 : data.length) + " bytes]"; }
  }
}
