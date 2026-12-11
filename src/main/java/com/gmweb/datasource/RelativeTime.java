package com.gmweb.datasource;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.gmweb.datasource.DataContract.Filter;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

/** A DATETIME predicate resolved by the platform into a half-open interval of UTC instants. */
@JsonDeserialize(using = RelativeTimeDeserializer.class)
public record RelativeTime(Mode mode, TimeBucket.Unit unit, int amount, String timeZone) {
  public static final int MAX_AMOUNT = 365;

  public enum Mode { ROLLING, PREVIOUS_CALENDAR, CURRENT_CALENDAR }

  public RelativeTime {
    if (mode == null || unit == null) throw new IllegalArgumentException("请选择相对时间的方式和单位");
    if (amount < 1 || amount > MAX_AMOUNT) throw new IllegalArgumentException("相对时间数量必须为 1–365");
    if (mode == Mode.ROLLING) {
      if (unit == TimeBucket.Unit.MONTH || timeZone != null && !TimeBucket.UTC.equals(timeZone))
        throw new IllegalArgumentException("滚动时间支持分钟、小时、天和周，使用 UTC");
      timeZone = TimeBucket.UTC;
    } else {
      if (!unit.calendar()) throw new IllegalArgumentException("日历时间支持天、周和月");
      if (mode == Mode.CURRENT_CALENDAR && amount != 1) throw new IllegalArgumentException("当前日历周期的数量必须为 1");
      TimeBucket.zone(timeZone);
    }
  }

  public Bounds resolve(Instant reference) {
    if (mode == Mode.ROLLING) {
      Instant end = reference.truncatedTo(ChronoUnit.MILLIS);
      Duration duration = switch (unit) {
        case MINUTE -> Duration.ofMinutes(amount);
        case HOUR -> Duration.ofHours(amount);
        case DAY -> Duration.ofDays(amount);
        case WEEK -> Duration.ofDays(7L * amount);
        case MONTH -> throw new IllegalStateException("滚动时间不支持月份");
      };
      return new Bounds(end.minus(duration), end);
    }

    ZoneId zone = TimeBucket.zone(timeZone);
    LocalDate localDate = reference.atZone(zone).toLocalDate();
    LocalDate boundary = switch (unit) {
      case DAY -> localDate;
      case WEEK -> localDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
      case MONTH -> localDate.withDayOfMonth(1);
      default -> throw new IllegalStateException("日历时间单位无效");
    };
    LocalDate start = mode == Mode.CURRENT_CALENDAR ? boundary : shift(boundary, -amount);
    LocalDate end = mode == Mode.CURRENT_CALENDAR ? shift(boundary, 1) : boundary;
    return new Bounds(start.atStartOfDay(zone).toInstant(), end.atStartOfDay(zone).toInstant());
  }

  private LocalDate shift(LocalDate date, int count) {
    return switch (unit) {
      case DAY -> date.plusDays(count);
      case WEEK -> date.plusWeeks(count);
      case MONTH -> date.plusMonths(count);
      default -> throw new IllegalStateException("日历时间单位无效");
    };
  }

  /** Order follows flat filters, then the condition tree in depth-first order. */
  public static List<Bounds> resolveAll(List<Filter> filters, Instant reference) {
    return filters.stream().filter(Filter::usesRelativeTime).map(filter -> filter.relativeTime().resolve(reference)).toList();
  }

  public record Bounds(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant startInclusive,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Instant endExclusive) {
    public Bounds {
      if (startInclusive == null || endExclusive == null || startInclusive.isAfter(endExclusive)
          || startInclusive.getNano() % 1_000_000 != 0 || endExclusive.getNano() % 1_000_000 != 0)
        throw new IllegalArgumentException("相对时间的冻结区间无效");
    }
  }
}
