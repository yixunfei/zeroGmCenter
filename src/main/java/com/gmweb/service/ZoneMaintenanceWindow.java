package com.gmweb.service;

import com.gmweb.model.Zone;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;

/** A platform-maintained interval in the operator's chosen time zone. */
public final class ZoneMaintenanceWindow {
  private static final Set<String> TIME_ZONES = ZoneId.getAvailableZoneIds();
  private static final Instant FIRST_STORABLE = Instant.ofEpochSecond(1);
  private static final Instant LAST_STORABLE = Instant.ofEpochSecond(Integer.MAX_VALUE);

  private ZoneMaintenanceWindow() {}

  static Preview preview(Draft draft) {
    if (draft == null || draft.timeZone() == null || draft.timeZone().length() > 80
        || !TIME_ZONES.contains(draft.timeZone())) throw new IllegalArgumentException("请选择有效的时区");
    ZoneId zone = ZoneId.of(draft.timeZone());
    Endpoint start = resolve(draft.startLocal(), draft.startOffset(), zone);
    Endpoint end = resolve(draft.endLocal(), draft.endOffset(), zone);
    String error = start.instant() != null && end.instant() != null && !end.instant().isAfter(start.instant())
        ? "维护结束时间必须晚于开始时间" : null;
    return new Preview(start, end, error, start.error() == null && end.error() == null && error == null);
  }

  private static Endpoint resolve(String local, String selected, ZoneId zone) {
    if (local == null || !local.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(?::[0-9]{2})?"))
      return new Endpoint(null, List.of(), "请输入当地日期和时间");
    LocalDateTime time;
    try {
      time = LocalDateTime.parse(local);
    } catch (DateTimeParseException invalid) {
      return new Endpoint(null, List.of(), "请输入有效的当地日期和时间");
    }
    var offsets = zone.getRules().getValidOffsets(time);
    if (offsets.isEmpty()) return new Endpoint(null, List.of(), "该当地时间因时区切换而不存在");
    var choices = offsets.stream().map(ZoneOffset::toString).toList();
    if (selected == null && offsets.size() == 1) selected = choices.get(0);
    int index = selected == null ? -1 : choices.indexOf(selected);
    if (index < 0) return new Endpoint(null, choices, "请选择该当地时间对应的 UTC 偏移");
    Instant instant = time.toInstant(offsets.get(index));
    if (instant.isBefore(FIRST_STORABLE) || instant.isAfter(LAST_STORABLE))
      return new Endpoint(null, choices, "时间超出数据库支持的区间（1970 至 2038 年）");
    return new Endpoint(instant, choices, null);
  }

  static View view(Zone zone) {
    return new View(zone.getVersion(), zone.getMaintenanceStartsAt(), zone.getMaintenanceEndsAt(), zone.getMaintenanceZoneId());
  }

  public record Draft(String timeZone, String startLocal, String endLocal, String startOffset, String endOffset) {}
  public record Change(Long version, Draft window) {}
  public record Endpoint(Instant instant, List<String> offsetOptions, String error) {}
  public record Preview(Endpoint start, Endpoint end, String error, boolean valid) {}
  public record View(long version, Instant startsAt, Instant endsAt, String timeZone) {}
}
