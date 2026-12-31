package tech.wenisch.contextcrate.role;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.SystemSettingsService;

/**
 * Meters answers and searches per user. Parallel requests and requests per minute are counted per application instance,
 * answers per day in the database.
 */
@Component
public class UsageGuard {
  /** One running request. Close it when the last byte is sent; closing twice is harmless. */
  public interface Ticket extends AutoCloseable {
    /** Counts an answer towards the daily limit. A follow-up turn of the same question is not another answer. */
    void countAnswer();
    @Override void close();
  }

  private static final class Usage {
    int running;
    final ArrayDeque<Long> recent = new ArrayDeque<>();
  }

  private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
  private final CrateAccessService access;
  private final PermissionService permissions;
  private final JdbcTemplate jdbc;
  private final SystemSettingsService settings;
  private final ConcurrentHashMap<UUID, Usage> usages = new ConcurrentHashMap<>();

  public UsageGuard(CrateAccessService access, PermissionService permissions, JdbcTemplate jdbc, SystemSettingsService settings) {
    this.access = access; this.permissions = permissions; this.jdbc = jdbc; this.settings = settings;
  }

  /** Starts a request of the current caller; a crate's API key counts for the user responsible for the crate. */
  public Ticket open(UUID crateId) {
    UUID userId = access.callingUser().orElseGet(() -> permissions.responsibleUser(crateId));
    if (userId == null) return ticket(null, null, 0);
    var allowed = permissions.forUser(userId);
    if (allowed.unrestricted()) return ticket(null, null, 0);
    var usage = usages.computeIfAbsent(userId, ignored -> new Usage());
    enter(usage, allowed.limit(Limit.PARALLEL_ANSWERS), allowed.limit(Limit.REQUESTS_PER_MINUTE), System.nanoTime());
    return ticket(usage, userId, allowed.limit(Limit.ANSWERS_PER_DAY));
  }

  private static void enter(Usage usage, long parallel, long perMinute, long now) {
    synchronized (usage) {
      while (!usage.recent.isEmpty() && now - usage.recent.peekFirst() >= MINUTE) usage.recent.removeFirst();
      if (parallel > 0 && usage.running >= parallel)
        throw LimitExceededException.usage(Limit.PARALLEL_ANSWERS.label() + ": the limit of " + parallel + " is reached. Wait until a running request is finished.", 1);
      if (perMinute > 0) {
        if (usage.recent.size() >= perMinute) {
          // The request that has to leave the window before there is room, also after the limit was lowered.
          long blocking = usage.recent.stream().skip(usage.recent.size() - perMinute).findFirst().orElseThrow();
          throw LimitExceededException.usage(Limit.REQUESTS_PER_MINUTE.label() + ": the limit of " + perMinute + " is reached. Try again shortly.",
              TimeUnit.NANOSECONDS.toSeconds(MINUTE - (now - blocking)) + 1);
        }
        usage.recent.addLast(now);
      }
      usage.running++;
    }
  }

  private Ticket ticket(Usage usage, UUID userId, long perDay) {
    var closed = new AtomicBoolean();
    return new Ticket() {
      @Override public void countAnswer() { if (perDay > 0) count(userId, perDay); }
      @Override public void close() {
        if (usage != null && closed.compareAndSet(false, true)) synchronized (usage) { usage.running--; }
      }
    };
  }

  private void count(UUID userId, long perDay) {
    ZoneId zone = settings.timeZone();
    var today = java.sql.Date.valueOf(LocalDate.now(zone));
    if (increment(userId, today, perDay)) return;
    try {
      if (jdbc.queryForObject("select count(*) from usage_daily where user_id = ? and usage_date = ?", Long.class, userId, today) == 0) {
        jdbc.update("insert into usage_daily(user_id, usage_date, answers) values (?, ?, 1)", userId, today);
        return;
      }
    } catch (DuplicateKeyException another) {
      if (increment(userId, today, perDay)) return;
    }
    var now = ZonedDateTime.now(zone);
    throw LimitExceededException.usage(Limit.ANSWERS_PER_DAY.label() + ": the limit of " + perDay + " is reached. It starts again at midnight.",
        Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(zone)).toSeconds());
  }

  private boolean increment(UUID userId, java.sql.Date today, long perDay) {
    return jdbc.update("update usage_daily set answers = answers + 1 where user_id = ? and usage_date = ? and answers < ?", userId, today, perDay) > 0;
  }

  public long answersToday(UUID userId) {
    return jdbc.queryForList("select answers from usage_daily where user_id = ? and usage_date = ?", Long.class, userId,
        java.sql.Date.valueOf(LocalDate.now(settings.timeZone()))).stream().findFirst().orElse(0L);
  }

  /** For controllers that are constructed by hand, without roles. */
  public static Ticket open(UsageGuard guard, UUID crateId) {
    return guard != null ? guard.open(crateId) : new Ticket() {
      @Override public void countAnswer() {}
      @Override public void close() {}
    };
  }
}
