package tech.wenisch.contextcrate.service;

import jakarta.annotation.PreDestroy;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.config.CrateContext;

/**
 * Runs the local model downloads an owner asked for, one at a time and off the request thread. Nothing is downloaded
 * unless {@link #start} is called, and it is only called from the confirmed button in the crate settings.
 */
@Service
public class ModelDownloadService {
  private static final Logger log = LoggerFactory.getLogger(ModelDownloadService.class);

  public enum Kind { EMBEDDING, RERANKING }

  public enum State { IDLE, RUNNING, READY, FAILED }

  public record Status(State state, String message) {
    static final Status IDLE = new Status(State.IDLE, null);
  }

  @FunctionalInterface
  public interface Download {
    void run() throws Exception;
  }

  private record Key(UUID crateId, Kind kind) {}

  private final ConcurrentHashMap<Key, Status> states = new ConcurrentHashMap<>();
  private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
    Thread thread = new Thread(task, "model-download");
    thread.setDaemon(true);
    return thread;
  });

  public Status status(UUID crateId, Kind kind) {
    return states.getOrDefault(new Key(crateId, kind), Status.IDLE);
  }

  /** Starts the download unless one for this crate and model kind is already running. {@code onReady} follows a success. */
  public Status start(UUID crateId, Kind kind, Download download, Runnable onReady) {
    Key key = new Key(crateId, kind);
    Status running = new Status(State.RUNNING, null);
    Status current = states.compute(key, (ignored, old) -> old != null && old.state() == State.RUNNING ? old : running);
    if (current != running) return current;
    executor.execute(() -> {
      try (var ignored = CrateContext.use(crateId)) {
        download.run();
        states.put(key, new Status(State.READY, null));
      } catch (Exception | LinkageError e) {
        log.warn("Downloading the local {} model failed. crateId={}", kind, crateId, e);
        states.put(key, new Status(State.FAILED, explain(e)));
        return;
      }
      onReady.run();
    });
    return running;
  }

  static String explain(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConnectException || cause instanceof UnknownHostException
          || cause instanceof UnresolvedAddressException || cause instanceof HttpTimeoutException)
        return "The download server could not be reached. Without internet access, put the model files on the server "
            + "and set the offline bundle path.";
    }
    String message = error.getMessage();
    return message == null || message.isBlank() ? "The download failed. See the server log." : message;
  }

  @PreDestroy
  void close() {
    executor.shutdownNow();
  }
}
