package tech.wenisch.contextcrate.config;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

/**
 * Loads a registration when it is first needed rather than while the application starts, so that an identity provider that is
 * unreachable or wrongly configured only switches single sign-on off. A failure is remembered for a short while, then tried again.
 * Loading happens beside the request: a provider that does not answer keeps nobody waiting for longer than {@code patience}.
 */
final class LazyClientRegistrationRepository implements ClientRegistrationRepository {
  private static final Logger log = LoggerFactory.getLogger(LazyClientRegistrationRepository.class);

  private final Function<String, ClientRegistration> loader;
  private final long retryAfterNanos;
  private final Duration patience;
  private final Map<String, ClientRegistration> loaded = new ConcurrentHashMap<>();
  private final Map<String, Long> failed = new ConcurrentHashMap<>();
  private final Map<String, CompletableFuture<ClientRegistration>> loading = new ConcurrentHashMap<>();

  /** @param loader returns null for an id that is not configured, and throws when a configured one cannot be loaded */
  LazyClientRegistrationRepository(Function<String, ClientRegistration> loader, Duration retryAfter, Duration patience) {
    this.loader = loader;
    this.retryAfterNanos = retryAfter.toNanos();
    this.patience = patience;
  }

  /** Null while the registration is not there: not configured, failed, or still loading. */
  @Override
  public ClientRegistration findByRegistrationId(String id) {
    ClientRegistration found = loaded.get(id);
    if (found != null) return found;
    Long failedAt = failed.get(id);
    if (failedAt != null && System.nanoTime() - failedAt < retryAfterNanos) return null;
    try {
      return loading.computeIfAbsent(id, this::load).get(patience.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException | TimeoutException e) {
      return null;
    }
  }

  /** One load per id at a time. Ids come from the URL, so nothing is kept for one that is not configured. */
  private CompletableFuture<ClientRegistration> load(String id) {
    var result = new CompletableFuture<ClientRegistration>();
    Thread.ofVirtual().name("oidc-discovery").start(() -> {
      ClientRegistration found = loaded.get(id);
      try {
        if (found == null) found = loader.apply(id);
        if (found != null) {
          loaded.put(id, found);
          failed.remove(id);
        }
      } catch (RuntimeException e) {
        failed.put(id, System.nanoTime());
        log.warn("Single sign-on is unavailable: the OIDC client registration '{}' cannot be loaded ({}). It is tried again at the next sign-in.",
            id, causes(e));
      } finally {
        loading.remove(id, result);
        result.complete(found);
      }
    });
    return result;
  }

  private static String causes(Throwable error) {
    StringBuilder text = new StringBuilder(String.valueOf(error.getMessage()));
    for (Throwable cause = error.getCause(); cause != null && cause != cause.getCause(); cause = cause.getCause())
      text.append("; caused by: ").append(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
    return text.toString();
  }
}
