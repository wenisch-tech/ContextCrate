package tech.wenisch.contextcrate.service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import org.springframework.scheduling.support.CronExpression;

/** Five-field Unix cron adapter backed by Spring's tested cron evaluator. */
public final class IngestionSchedule {
  private IngestionSchedule() {}

  public static CronExpression parse(String expression) {
    if (expression == null || expression.isBlank())
      throw new IllegalArgumentException("A cron expression is required for scheduled jobs");
    String value = expression.trim().replaceAll("\\s+", " ");
    if (value.split(" ").length != 5)
      throw new IllegalArgumentException("Cron expressions must have five fields: minute hour day month weekday");
    try {
      return CronExpression.parse("0 " + value);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid five-field cron expression: " + expression, e);
    }
  }

  /** The shortest time between two occurrences, looking at the next ones only; a schedule such as {@code 0,5 7 * * *} is irregular. */
  public static Duration shortestInterval(String expression) {
    CronExpression cron = parse(expression);
    // Without a time zone: a change to daylight-saving time is not a shorter interval.
    LocalDateTime previous = cron.next(LocalDateTime.now());
    Duration shortest = Duration.ofDays(3650);
    for (int i = 0; previous != null && i < 1500; i++) {
      LocalDateTime next = cron.next(previous);
      if (next == null) break;
      Duration gap = Duration.between(previous, next);
      if (gap.compareTo(shortest) < 0) shortest = gap;
      previous = next;
    }
    return shortest;
  }

  public static boolean matches(String expression, ZonedDateTime time) {
    CronExpression cron = parse(expression);
    ZonedDateTime previousMinute = time.withSecond(0).withNano(0).minusMinutes(1);
    ZonedDateTime next = cron.next(previousMinute);
    return next != null && next.toInstant().equals(time.withSecond(0).withNano(0).toInstant());
  }
}
