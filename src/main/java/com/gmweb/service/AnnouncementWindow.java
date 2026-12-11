package com.gmweb.service;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;

record AnnouncementWindow(Instant publishAt, Instant expireAt) {
  static final String FIELD = "schedule";

  static AnnouncementWindow parse(Object input, Instant now) {
    if (!(input instanceof Map<?, ?> schedule) || !Set.of("publishAt", "expireAt").containsAll(schedule.keySet()))
      throw new IllegalArgumentException("公告排程需要发布时间和可选失效时间");
    Instant publish = time(schedule.get("publishAt"));
    Instant expiry = schedule.containsKey("expireAt") ? time(schedule.get("expireAt")) : null;
    if (!publish.isAfter(now) || (expiry != null && !expiry.isAfter(publish)))
      throw new IllegalArgumentException("公告发布时间必须在未来，失效时间必须晚于发布时间");
    return new AnnouncementWindow(publish, expiry);
  }

  private static Instant time(Object value) {
    if (!(value instanceof String text)) throw invalid();
    Instant time;
    try {
      time = Instant.parse(text);
    } catch (DateTimeParseException malformed) {
      throw invalid();
    }
    if (time.getNano() != 0 || time.getEpochSecond() > Integer.MAX_VALUE) throw invalid();
    return time;
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("公告排程需要可保存的 UTC 时间，精确到秒");
  }
}
