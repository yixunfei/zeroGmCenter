package com.gmweb.datasource;

import java.time.ZoneId;
import java.util.Set;

/** A group boundary returned as the UTC instant at the start of the bucket. */
public record TimeBucket(Unit unit, String timeZone) {
  public static final String UTC = "UTC";
  private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();

  public enum Unit {
    MINUTE, HOUR, DAY, WEEK, MONTH;

    public boolean calendar() {
      return switch (this) {
        case DAY, WEEK, MONTH -> true;
        case MINUTE, HOUR -> false;
      };
    }
  }

  public enum Support { UTC_ONLY, CALENDAR_ZONES, UNSUPPORTED }

  public TimeBucket {
    if (unit == null) throw new IllegalArgumentException("请选择时间分桶粒度");
    timeZone = timeZone == null ? UTC : timeZone;
    zone(timeZone);
    if (!unit.calendar() && !UTC.equals(timeZone))
      throw new IllegalArgumentException("分钟和小时分桶使用 UTC");
  }

  static ZoneId zone(String name) {
    if (name == null || !ZONES.contains(name)) throw new IllegalArgumentException("请选择有效的 IANA 时区");
    return ZoneId.of(name);
  }

  public static Support support(ConnectorType connector) {
    return switch (connector) {
      case MYSQL -> Support.UTC_ONLY;
      case TIMESCALEDB, CLICKHOUSE, MONGODB, ELASTICSEARCH -> Support.CALENDAR_ZONES;
      case HTTP_JSON -> Support.UNSUPPORTED;
    };
  }
}
