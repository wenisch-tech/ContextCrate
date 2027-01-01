package tech.wenisch.contextcrate.domain;

public final class PipelineTypes {
  private PipelineTypes() {}

  public enum RunStatus {
    RUNNING,
    PAUSED,
    COMPLETED,
    /** Finished, but some sources could not be fetched (for example an unreachable site). */
    COMPLETED_WITH_WARNINGS,
    FAILED,
    CANCELLED
  }

  public enum FrontierStatus {
    PENDING,
    QUEUED,
    FETCHED,
    EXCLUDED,
    FAILED
  }

  public enum WorkStage {
    WEB_FETCH,
    GIT_FETCH,
    OBJECT_FETCH,
    NEXTCLOUD_FETCH,
    BROWSER_FETCH,
    PARSE,
    DISCOVERY,
    EXTRACT,
    INDEX,
    /** Describes one image with a vision model (opt-in per crate). */
    IMAGE_DESCRIBE,
    /** Scores one answer with the judge model (RAG evaluation, opt-in per crate). */
    EVALUATE,
    /** Reads the names and facts of a memory entry whose store call did not wait. */
    MEMORY_READ
  }

  public enum ExtractionType {
    IP_ADDRESS,
    REGEX
  }

  public enum WorkStatus {
    PENDING,
    PROCESSING,
    RETRY_WAITING,
    COMPLETED,
    FAILED,
    CANCELLED,
    DEAD_LETTERED
  }

  public enum FetchOutcome {
    SUCCEEDED,
    HTTP_ERROR,
    BLOCKED,
    TOO_LARGE,
    UNSUPPORTED,
    FAILED
  }
}
