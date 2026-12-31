package tech.wenisch.contextcrate.role;

/**
 * A role does not allow something, or a limit of it is reached. An {@link IllegalStateException}, so that forms which already
 * show a refused change show this one as well.
 */
public class LimitExceededException extends IllegalStateException {
  private final int status;
  private final long retryAfterSeconds;

  private LimitExceededException(String message, int status, long retryAfterSeconds) {
    super(message);
    this.status = status;
    this.retryAfterSeconds = retryAfterSeconds;
  }

  public static LimitExceededException notAllowed(String message) { return new LimitExceededException(message, 403, 0); }
  /** Something has to be removed, or the limit raised, before it works again. */
  public static LimitExceededException quota(String message) { return new LimitExceededException(message, 409, 0); }
  /** Works again by itself after a while. */
  public static LimitExceededException usage(String message, long retryAfterSeconds) { return new LimitExceededException(message, 429, Math.max(1, retryAfterSeconds)); }

  public int status() { return status; }
  public long retryAfterSeconds() { return retryAfterSeconds; }

  /** Finds a refused limit behind wrapping exceptions; trying such work again cannot help. */
  public static LimitExceededException in(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof LimitExceededException limit) return limit;
    return null;
  }
}
