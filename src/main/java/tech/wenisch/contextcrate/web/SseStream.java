package tech.wenisch.contextcrate.web;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.wenisch.contextcrate.answer.AnswerCancelledException;

/**
 * One server-sent event stream to a client, for an answer that is written while the client reads it.
 *
 * <p>It knows when the client has gone: a write that fails marks the stream {@linkplain #gone() gone} and stops its keep-alive.
 * {@link #sendOrCancel} turns that into an {@link AnswerCancelledException}, so an answer that is being generated stops being
 * generated when nobody is reading it. It also keeps a quiet connection open: an answer that is held back until it was verified
 * leaves the stream silent for as long as the model needs, and a proxy or client that sees nothing for a minute or so closes it.
 * A keep-alive comment ({@code : keep-alive}) is an event every client ignores, and is sent only while the stream is idle.
 */
final class SseStream {
  /** How often an idle stream gets a keep-alive comment. Lowered by tests. */
  static volatile long keepAliveMillis = 15_000;

  private static final ScheduledExecutorService SCHEDULER =
      Executors.newSingleThreadScheduledExecutor(
          task -> {
            var thread = new Thread(task, "sse-keep-alive");
            thread.setDaemon(true);
            return thread;
          });

  private final SseEmitter emitter = new SseEmitter(180_000L);
  private final AtomicBoolean activity = new AtomicBoolean();
  private volatile boolean gone;
  private volatile ScheduledFuture<?> keepAlive;

  /** The response that starts the stream. The headers keep a reverse proxy (nginx) from collecting the events before it forwards them. */
  ResponseEntity<SseEmitter> response() {
    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_EVENT_STREAM)
        .header("Cache-Control", "no-cache")
        .header("X-Accel-Buffering", "no")
        .body(emitter);
  }

  boolean gone() {
    return gone;
  }

  /** Sends an event without a name (the OpenAI style); false when the client is gone. */
  boolean send(Object data) {
    return deliver(SseEmitter.event().data(data), true);
  }

  /** Sends a named event; false when the client is gone. */
  boolean send(String name, Object data) {
    return deliver(SseEmitter.event().name(name).data(data), true);
  }

  /** As {@link #send(Object)}, but a client that is gone ends the answer: throws {@link AnswerCancelledException}. */
  void sendOrCancel(Object data) {
    if (!send(data)) throw new AnswerCancelledException();
  }

  /** As {@link #send(String, Object)}, but a client that is gone ends the answer: throws {@link AnswerCancelledException}. */
  void sendOrCancel(String name, Object data) {
    if (!send(name, data)) throw new AnswerCancelledException();
  }

  /** Keeps the stream open while it is quiet. Idempotent; ended by {@link #stop()}, {@link #complete()} or a client that is gone. */
  void startKeepAlive() {
    if (keepAlive != null) return;
    long interval = keepAliveMillis;
    keepAlive =
        SCHEDULER.scheduleAtFixedRate(
            () -> {
              // A comment sent here does not count as activity, or the next tick would take it for a busy stream.
              if (!activity.getAndSet(false)) deliver(SseEmitter.event().comment("keep-alive"), false);
            },
            interval,
            interval,
            TimeUnit.MILLISECONDS);
  }

  void stop() {
    var task = keepAlive;
    if (task != null) task.cancel(false);
  }

  void complete() {
    stop();
    try {
      emitter.complete();
    } catch (RuntimeException ignored) {
      // Already finished, for instance because the client left.
    }
  }

  void completeWithError(Throwable error) {
    stop();
    try {
      emitter.completeWithError(error);
    } catch (RuntimeException ignored) {
      // Already finished, for instance because the client left.
    }
  }

  private boolean deliver(SseEmitter.SseEventBuilder event, boolean real) {
    if (gone) return false;
    try {
      emitter.send(event);
      if (real) activity.set(true);
      return true;
    } catch (Exception clientLeft) {
      gone = true;
      stop();
      return false;
    }
  }
}
