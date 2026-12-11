package com.gmweb.datasource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static com.gmweb.datasource.RelativeTime.Mode.*;
import static com.gmweb.datasource.TimeBucket.Unit.*;
import static org.assertj.core.api.Assertions.*;

class RelativeTimeTest {
  private final ObjectMapper json = new ObjectMapper();

  @Test void rollingUsesOneMillisecondReferenceAndFixedDayLength() {
    var reference = Instant.parse("2026-11-01T13:00:00.123987Z");
    var filter = new Filter("created", Operator.IN_RELATIVE_TIME, null, Filter.Requirement.ROOT,
        new RelativeTime(ROLLING, DAY, 1, null), null);
    var request = new ReadRequest("game", "players", List.of("created"), List.of(filter), List.of(), 10,
        null, null, null, null, new ConditionGroup(ConditionGroup.Logic.OR, List.of(filter), List.of()));
    var resolved = request.resolveRelativeTime(reference);
    var bounds = new RelativeTime.Bounds(Instant.parse("2026-10-31T13:00:00.123Z"), Instant.parse("2026-11-01T13:00:00.123Z"));
    assertThat(resolved.filters().get(0).requireTimeBounds()).isEqualTo(bounds);
    assertThat(resolved.filterGroup().filters().get(0).requireTimeBounds()).isEqualTo(bounds);
    assertThat(resolved.resolveRelativeTime(reference.plusSeconds(30))).isEqualTo(resolved);
    assertThat(filter.timeBounds()).isNull();
  }

  @Test void calendarsRespectDstMondayAndMonthRollover() {
    var day = new RelativeTime(PREVIOUS_CALENDAR, DAY, 1, "America/New_York");
    assertWindow(day, "2026-11-02T12:00:00Z", "2026-11-01T04:00:00Z", "2026-11-02T05:00:00Z");
    assertWindow(day, "2026-03-09T12:00:00Z", "2026-03-08T05:00:00Z", "2026-03-09T04:00:00Z");
    assertWindow(new RelativeTime(CURRENT_CALENDAR, WEEK, 1, "Asia/Shanghai"),
        "2026-12-06T16:00:00Z", "2026-12-06T16:00:00Z", "2026-12-13T16:00:00Z");
    assertWindow(new RelativeTime(PREVIOUS_CALENDAR, MONTH, 2, "Asia/Shanghai"),
        "2027-02-01T00:00:00Z", "2026-11-30T16:00:00Z", "2027-01-31T16:00:00Z");
    // Samoa skipped a calendar day. The previous local day is an empty interval.
    assertWindow(new RelativeTime(PREVIOUS_CALENDAR, DAY, 1, "Pacific/Apia"),
        "2011-12-30T11:00:00Z", "2011-12-30T10:00:00Z", "2011-12-30T10:00:00Z");
  }

  @Test void wireAcceptsTypedPolicyAndIgnoresClientSuppliedBounds() throws Exception {
    var input = """
        {"field":"created","operator":"IN_RELATIVE_TIME","relativeTime":{"mode":"ROLLING","unit":"MINUTE","amount":15},
        "timeBounds":{"startInclusive":"2026-01-01T00:00:00Z","endExclusive":"2026-01-31T00:00:00Z"},"requirement":"FILTER_ONLY"}
        """;
    Filter filter = json.readValue(input, Filter.class);
    assertThat(filter.relativeTime()).isEqualTo(new RelativeTime(ROLLING, MINUTE, 15, "UTC"));
    assertThat(filter.timeBounds()).isNull();
    assertThat(filter.requirement()).isEqualTo(Filter.Requirement.ANY);
    assertThat(json.readValue(json.writeValueAsBytes(filter), Filter.class)).isEqualTo(filter);
    var query = new ReadRequest("game", "players", List.of("created"), List.of(filter), List.of(), 10);
    assertThatCode(() -> QuerySafety.validate(query, List.of(new Field("created", ValueType.DATETIME, false))))
        .doesNotThrowAnyException();
    assertThatIllegalArgumentException().isThrownBy(() -> QuerySafety.validate(query, List.of(new Field("created", ValueType.DATE, false))));
  }

  @Test void rejectsAmbiguousAndOutOfBoundsPolicies() {
    String template = "{\"mode\":\"ROLLING\",\"unit\":\"HOUR\",\"amount\":1%s}";
    for (String suffix : List.of(",\"amount\":2", ",\"timeZone\":\"America/New_York\"", ",\"extra\":{}"))
      assertThatThrownBy(() -> json.readValue(template.formatted(suffix), RelativeTime.class)).isInstanceOf(java.io.IOException.class);
    for (String amount : List.of("0", "366", "1.0", "\"1\"", "null"))
      assertThatThrownBy(() -> json.readValue(template.formatted("").replace(":1", ":" + amount), RelativeTime.class))
          .isInstanceOf(java.io.IOException.class);
    assertThatIllegalArgumentException().isThrownBy(() -> new RelativeTime(PREVIOUS_CALENDAR, DAY, 1, "+08:00"));
    assertThatIllegalArgumentException().isThrownBy(() -> new RelativeTime(CURRENT_CALENDAR, DAY, 2, "UTC"));
  }

  private static void assertWindow(RelativeTime policy, String reference, String start, String end) {
    assertThat(policy.resolve(Instant.parse(reference))).isEqualTo(new RelativeTime.Bounds(Instant.parse(start), Instant.parse(end)));
  }
}
