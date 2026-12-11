package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MailLocalScheduleTest {
  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  @Test
  void requiresAnExplicitOffsetForARepeatedLocalTime() {
    var time = "2027-11-07T01:30";
    var unresolved = resolve(Map.of("scheduledLocalAt", time), NEW_YORK);
    assertThat(unresolved.errors()).containsExactly("请选择该当地时间对应的 UTC 偏移");
    assertThat(unresolved.data()).containsEntry("scheduledOffsetOptions", List.of("-04:00", "-05:00"))
        .doesNotContainKey("scheduledAt");
    assertThat(resolve(Map.of("scheduledLocalAt", time, "scheduledOffset", "-04:00"), NEW_YORK).data())
        .containsEntry("scheduledAt", "2027-11-07T05:30:00Z");
    assertThat(resolve(Map.of("scheduledLocalAt", time, "scheduledOffset", "-05:00"), NEW_YORK).data())
        .containsEntry("scheduledAt", "2027-11-07T06:30:00Z");
  }

  @Test
  void rejectsShiftedGapInvalidAndPastTimes() {
    assertThat(resolve(Map.of("scheduledLocalAt", "2027-03-14T02:30"), NEW_YORK).errors())
        .containsExactly("该当地时间因时区切换而不存在");
    assertThat(resolve(Map.of("scheduledLocalAt", "2027-02-31T06:30"), NEW_YORK).errors())
        .containsExactly("请输入有效的当地发送时间");
    assertThat(resolve(Map.of("scheduledLocalAt", "2025-01-01T06:30"), NEW_YORK).errors())
        .containsExactly("定时发送时间需要晚于当前时间");
  }

  @Test
  void takesTheChosenZoneAndChecksThePersistedTimestampRange() {
    assertThat(resolve(Map.of("scheduledLocalAt", "2027-01-01T20:30"), ZoneId.of("Asia/Shanghai")).data())
        .containsEntry("scheduledAt", "2027-01-01T12:30:00Z")
        .doesNotContainKey("scheduledLocalAt");
    assertThat(resolve(Map.of("scheduledLocalAt", "2038-01-19T03:14:07"), ZoneId.of("UTC")).errors()).isEmpty();
    assertThat(resolve(Map.of("scheduledLocalAt", "2038-01-19T03:14:08"), ZoneId.of("UTC")).errors()).isNotEmpty();
  }

  private static Result resolve(Map<String,Object> body, ZoneId zone) {
    var data = new LinkedHashMap<>(body);
    List<String> errors = new ArrayList<>();
    MailLocalSchedule.preview(body, data, zone, NOW, errors);
    return new Result(data, errors);
  }

  private record Result(Map<String,Object> data, List<String> errors) {}
}
