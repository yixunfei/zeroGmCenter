package com.gmweb.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/** Resolves a chosen wall-clock mail time without choosing a repeated-time offset implicitly. */
final class MailLocalSchedule {
  static final String LOCAL_AT = "scheduledLocalAt";
  static final String OFFSET = "scheduledOffset";
  static final String OFFSET_OPTIONS = "scheduledOffsetOptions";
  private static final Instant LAST_STORABLE = Instant.ofEpochSecond(Integer.MAX_VALUE);

  private MailLocalSchedule() {}

  static void preview(Map<String, Object> input, Map<String, Object> normalized, ZoneId zone, Instant now,
      List<String> errors) {
    normalized.remove(LOCAL_AT);
    normalized.remove(OFFSET);
    normalized.remove(OFFSET_OPTIONS);
    if (input.containsKey("scheduledAt")) {
      errors.add("请选择一种定时发送时间格式");
      return;
    }
    if (!(input.get(LOCAL_AT) instanceof String local)
        || !local.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(?::[0-9]{2})?")) {
      errors.add("请输入有效的当地发送时间");
      return;
    }
    LocalDateTime time;
    try {
      time = LocalDateTime.parse(local);
    } catch (DateTimeParseException invalid) {
      errors.add("请输入有效的当地发送时间");
      return;
    }
    List<ZoneOffset> offsets = zone.getRules().getValidOffsets(time);
    if (offsets.isEmpty()) {
      errors.add("该当地时间因时区切换而不存在");
      return;
    }
    Object selected = input.get(OFFSET);
    var offset = offsets.stream().filter(choice -> choice.toString().equals(selected)).findFirst().orElse(null);
    if (offset == null && (offsets.size() > 1 || selected != null)) {
      normalized.put(OFFSET_OPTIONS, offsets.stream().map(ZoneOffset::toString).toList());
      errors.add("请选择该当地时间对应的 UTC 偏移");
      return;
    }
    Instant scheduled = time.toInstant(offset == null ? offsets.get(0) : offset);
    if (!scheduled.isAfter(now)) {
      errors.add("定时发送时间需要晚于当前时间");
      return;
    }
    if (scheduled.isAfter(LAST_STORABLE)) {
      errors.add("发送时间需要在 2038-01-19 03:14:07 UTC 或之前");
      return;
    }
    normalized.put("scheduledAt", scheduled.toString());
  }
}
