package tech.wenisch.contextcrate.answer;

/**
 * Thrown by a live answer sink when nobody is listening any more (the client closed the connection). It travels up through the
 * provider, whose stream is closed on the way, which ends the request to the answer model instead of letting it generate an
 * answer that no one will read. It is not a failure of the answer, so callers end quietly.
 */
public class AnswerCancelledException extends RuntimeException {
  public AnswerCancelledException() { super("The client closed the connection", null, false, false); }
}
