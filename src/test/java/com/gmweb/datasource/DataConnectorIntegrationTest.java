package com.gmweb.datasource;

import com.fasterxml.jackson.databind.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.jdbc.JdbcConnector;
import com.gmweb.datasource.mongo.MongoConnector;
import com.gmweb.datasource.elastic.ElasticsearchConnector;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "GM_DATA_PLATFORM_CONNECTIONS", matches = ".+")
class DataConnectorIntegrationTest {
  record Fixture(ConnectionSettings settings, String password) {
    @Override public String toString() { return settings.databaseType().name(); }
  }

  @ParameterizedTest(name = "{0}: half-open relative time under OR and mandatory scope") @MethodSource("databases")
  void appliesRelativeTimeWindow(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      var object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var policy = new RelativeTime(RelativeTime.Mode.ROLLING, TimeBucket.Unit.DAY, 1, null);
      var window = new Filter("created_at", Operator.IN_RELATIVE_TIME, null, Filter.Requirement.ANY, policy, null);
      var group = new ConditionGroup(ConditionGroup.Logic.OR,
          List.of(window, new Filter("name", Operator.EQ, "P2-1")), List.of());
      var reference = java.time.Instant.parse("2026-01-02T12:00:00Z");
      var scope = List.of(new Filter("game_key", Operator.EQ, "alpha"));
      var request = new ReadRequest(object.namespace(), object.name(), List.of("name"), scope, List.of(), 20,
          null, null, null, null, group).resolveRelativeTime(reference);
      assertThat(session.read(request).rows()).containsExactly(Map.of("name", "Ada"));
      try (var cursor = session.openCursor(request)) {
        assertThat(cursor.next()).containsEntry("name", "Ada");
        assertThat(cursor.next()).isNull();
      }
      var aggregation = new Aggregation(List.of(), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
      var grouped = new ReadRequest(object.namespace(), object.name(), List.of("name"), List.of(scope.get(0), window),
          List.of(), 20, aggregation).resolveRelativeTime(reference);
      assertThat(session.read(grouped).rows().get(0).get(Aggregation.alias(0)).toString()).isEqualTo("1");
    }
  }
  static Stream<Fixture> databases() throws Exception {
    JsonNode tree = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_DATA_PLATFORM_CONNECTIONS"))));
    List<Fixture> fixtures = new ArrayList<>();
    for (JsonNode row : tree) {
      var settings = new ConnectionSettings(ConnectorType.valueOf(row.path("databaseType").asText()), row.path("host").asText(),
          row.path("port").asInt(), row.path("databaseName").asText(), row.path("username").asText(), row.path("authDatabase").asText(),
          row.path("tls").asBoolean(), row.path("allowPublicKeyRetrieval").asBoolean(), null, 10);
      fixtures.add(new Fixture(settings, Files.readString(Path.of(row.path("passwordFile").asText())).trim()));
    }
    return fixtures.stream();
  }
  private DataConnector connector(ConnectorType type) {
    return switch (type) {
      case MONGODB -> new MongoConnector(); case ELASTICSEARCH -> new ElasticsearchConnector();
      default -> new JdbcConnector(type);
    };
  }

  static Stream<Fixture> timescale() throws Exception {
    return databases().filter(fixture -> fixture.settings.databaseType() == ConnectorType.TIMESCALEDB);
  }

  @ParameterizedTest(name = "{0}: verified scalar cursor and metadata drift") @MethodSource("timescale")
  void verifiesTimescaleResultBeforeReadingRows(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      var metadata = session.fields("public", "players");
      var request = new ReadRequest("public", "players", List.of("name"),
          List.of(new Filter("game_key", Operator.EQ, "alpha")), List.of(new Sort("id", false)), 1);
      var name = QuerySafety.field(metadata, "name");
      try (var cursor = session.openVerifiedCursor(request, metadata, List.of(name), null)) {
        assertThat(cursor.next()).containsEntry("name", "Ada");
        assertThat(cursor.next()).containsEntry("name", "Lin");
        assertThat(cursor.next()).isNull();
      }
      var drift = new Field(name.name(), name.type(), name.nativeType(), !name.nullable());
      var stale = metadata.stream().map(field -> field.name().equals(name.name()) ? drift : field).toList();
      assertThatThrownBy(() -> session.openVerifiedCursor(request, stale, List.of(drift), null))
          .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
            assertThat(failure.reason()).isEqualTo(VerifiedCursorException.Reason.SCHEMA_DRIFT);
            assertThat(failure.rowQueryDispatched()).isTrue();
          });
      var balance = QuerySafety.field(metadata, "balance");
      var numeric = new ReadRequest("public", "players", List.of(balance.name()), List.of(), List.of(), 1);
      assertThatThrownBy(() -> session.openVerifiedCursor(numeric, metadata, List.of(balance), null))
          .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
            assertThat(failure.reason()).isEqualTo(VerifiedCursorException.Reason.UNSUPPORTED);
            assertThat(failure.rowQueryDispatched()).isFalse();
          });
    }
  }
  @ParameterizedTest(name = "{0}: connect, discover, filter and preview") @MethodSource("databases")
  void readsRealDatabaseWithScopeFilter(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      assertThat(session.probe().success()).isTrue();
      DataObject object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var inspected = session.fields(object.namespace(), object.name());
      assertThat(inspected).extracting(Field::name).contains("name", "server_id", "game_key");
      ReadRequest query = new ReadRequest(object.namespace(), "players", List.of("name", "server_id", "balance", "created_at"),
          List.of(new Filter("game_key", Operator.EQ, "alpha"), new Filter("server_id", Operator.EQ, "s1"),
              new Filter("created_at", Operator.GTE, "2026-01-01T12:00:00Z"),
              new Filter("created_at", Operator.LTE, "2026-01-01T12:00:00Z")), List.of(), 20);
      ReadResult result = session.readPreview(query, inspected);
      assertThat(result.rows()).hasSize(1);
      assertThat(result.rows().get(0)).containsEntry("name", "Ada");
      assertThat(java.time.Instant.parse(result.rows().get(0).get("created_at").toString()))
          .isEqualTo(java.time.Instant.parse("2026-01-01T12:00:00Z"));
      assertThat(result.truncated()).isFalse();
    }
  }
  @ParameterizedTest(name = "{0}: truncation and unknown fields") @MethodSource("databases")
  void boundsPreviewAndRejectsInjectedIdentifiers(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      DataObject object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      ReadResult result = session.read(new ReadRequest(object.namespace(), "players", List.of("name"), List.of(), List.of(new Sort("name", false)), 1));
      assertThat(result.rows()).hasSize(1);
      assertThat(result.truncated()).isTrue();
      assertThatThrownBy(() -> session.read(new ReadRequest(object.namespace(), "players", List.of("name; DROP TABLE players"), List.of(), List.of(), 1)))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
  @ParameterizedTest(name = "{0}: native cursor crosses internal batches") @MethodSource("databases")
  void streamsAllRowsAndGroups(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      var object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var filters = List.of(new Filter("game_key", Operator.EQ, "p2"));
      var request = new ReadRequest(object.namespace(), "players", List.of("name", "balance"), filters, List.of(new Sort("balance", false)), 20);
      try (var cursor = session.openCursor(request)) {
        Set<String> names = new HashSet<>(); Map<String, Object> row;
        while ((row = cursor.next()) != null) names.add(row.get("name").toString());
        assertThat(names).hasSize(425).contains("P2-1", "P2-425");
        assertThat(cursor.consistency()).isNotBlank();
      }
      var aggregation = new Aggregation(List.of("created_at", "name"),
          List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)),
          Map.of("created_at", new TimeBucket(TimeBucket.Unit.HOUR, null)));
      try (var cursor = session.openCursor(new ReadRequest(object.namespace(), "players", List.of("name"), filters, List.of(), 20, aggregation))) {
        Set<String> groups = new HashSet<>(); Map<String, Object> row;
        while ((row = cursor.next()) != null) {
          groups.add(row.get("name").toString());
          assertThat(row).containsEntry("created_at", "2026-01-04T12:00:00Z");
          assertThat(new java.math.BigDecimal(row.get(Aggregation.alias(0)).toString())).isEqualByComparingTo("1");
        }
        assertThat(groups).hasSize(425);
      }
    }
  }
  @ParameterizedTest(name = "{0}: full aggregates and empty input") @MethodSource("databases")
  void aggregatesAllMatchesAndHandlesEmpty(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      var object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var aggregation = new Aggregation(List.of(), List.of(
          new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null), new Aggregation.Metric(Aggregation.Operation.SUM, "balance"),
          new Aggregation.Metric(Aggregation.Operation.AVG, "balance"), new Aggregation.Metric(Aggregation.Operation.MIN, "balance"),
          new Aggregation.Metric(Aggregation.Operation.MAX, "balance"),
          new Aggregation.Metric(Aggregation.Operation.COUNT_NON_NULL, "balance")));
      var request = new ReadRequest(object.namespace(), "players", List.of("balance"), List.of(new Filter("game_key", Operator.EQ, "alpha")), List.of(), 1, aggregation);
      var row = session.read(request).rows().get(0);
      for (int i = 0; i < 6; i++) assertThat(new java.math.BigDecimal(row.get(Aggregation.alias(i)).toString()))
          .isEqualByComparingTo(List.of("2", "175.75", "87.875", "50.25", "125.50", "2").get(i));
      var empty = session.read(new ReadRequest(object.namespace(), "players", List.of("balance"), List.of(new Filter("game_key", Operator.EQ, "absent")), List.of(), 1, aggregation)).rows();
      assertThat(empty).hasSize(1);
      assertThat(new java.math.BigDecimal(empty.get(0).get(Aggregation.alias(0)).toString())).isEqualByComparingTo("0");
      assertThat(new java.math.BigDecimal(empty.get(0).get(Aggregation.alias(1)).toString())).isEqualByComparingTo("0");
      assertThat(new java.math.BigDecimal(empty.get(0).get(Aggregation.alias(5)).toString())).isEqualByComparingTo("0");
      assertThat(empty.get(0)).containsEntry(Aggregation.alias(2), null).containsEntry(Aggregation.alias(3), null).containsEntry(Aggregation.alias(4), null);
    }
  }

  @ParameterizedTest(name = "{0}: group timestamps into native time buckets") @MethodSource("databases")
  void groupsTimestampsAtNativeCalendarBoundaries(Fixture fixture) throws Exception {
    var type = fixture.settings.databaseType();
    try (var session = connector(type).open(fixture.settings, fixture.password, 1)) {
      var object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var counts = List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null));
      var filters = List.of(new Filter("game_key", Operator.EQ, "alpha"),
          new Filter("created_at", Operator.GTE, "2026-01-01T12:00:00Z"));
      String dayZone = type == ConnectorType.MYSQL ? "UTC" : "America/New_York";
      var day = new Aggregation(List.of("created_at"), counts,
          Map.of("created_at", new TimeBucket(TimeBucket.Unit.DAY, dayZone)));
      var request = new ReadRequest(object.namespace(), object.name(), List.of("created_at"), filters, List.of(), 1, day);
      String start = type == ConnectorType.MYSQL ? "T00:00:00Z" : "T05:00:00Z";
      ReadResult preview = session.readPreview(request, session.fields(object.namespace(), object.name()));
      assertThat(preview.rows()).hasSize(1);
      assertThat(preview.rows().get(0)).containsEntry("created_at", "2026-01-01" + start);
      assertThat(preview.truncated()).isTrue();
      try (var cursor = session.openCursor(request)) {
        assertThat(cursor.next()).containsEntry("created_at", "2026-01-01" + start);
        assertThat(cursor.next()).containsEntry("created_at", "2026-01-02" + start);
        assertThat(cursor.next()).isNull();
      }
      Map<TimeBucket.Unit, String> starts = Map.of(
          TimeBucket.Unit.MINUTE, "2026-01-01T12:00:00Z", TimeBucket.Unit.HOUR, "2026-01-01T12:00:00Z",
          TimeBucket.Unit.WEEK, "2025-12-29T00:00:00Z", TimeBucket.Unit.MONTH, "2026-01-01T00:00:00Z");
      for (var entry : starts.entrySet()) {
        var bucketed = new Aggregation(List.of("created_at"), counts,
            Map.of("created_at", new TimeBucket(entry.getKey(), null)));
        var grouped = session.read(new ReadRequest(object.namespace(), object.name(), List.of("created_at"),
            filters, List.of(), 20, bucketed));
        var first = grouped.rows().get(0);
        assertThat(first).containsEntry("created_at", entry.getValue());
        assertThat(first.get(Aggregation.alias(0)).toString()).isEqualTo(entry.getKey().calendar() ? "2" : "1");
        assertThat(grouped.rows()).hasSize(entry.getKey().calendar() ? 1 : 2);
      }
    }
  }

  @ParameterizedTest(name = "{0}: retain the mandatory scope outside nested boolean alternatives") @MethodSource("databases")
  void combinesBooleanGroupsWithScope(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      var object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var grouped = new ConditionGroup(ConditionGroup.Logic.OR, List.of(new Filter("name", Operator.EQ, "Ada")),
          List.of(new ConditionGroup(ConditionGroup.Logic.AND,
              List.of(new Filter("name", Operator.IN, List.of("Lin", "P2-1")), new Filter("balance", Operator.GT, 10)), List.of()),
              new ConditionGroup(ConditionGroup.Logic.AND, List.of(new Filter("name", Operator.EQ, "P2-2")), List.of())));
      var request = new ReadRequest(object.namespace(), object.name(), List.of("name"),
          List.of(new Filter("game_key", Operator.EQ, "alpha")), List.of(new Sort("name", false)), 1,
          null, null, null, null, grouped);
      var preview = session.read(request);
      assertThat(preview.rows()).containsExactly(Map.of("name", "Ada"));
      assertThat(preview.truncated()).isTrue();
      try (var cursor = session.openCursor(request)) {
        assertThat(cursor.next()).containsEntry("name", "Ada");
        assertThat(cursor.next()).containsEntry("name", "Lin");
        assertThat(cursor.next()).isNull();
      }
    }
  }
  @ParameterizedTest(name = "{0}: exact distinct capability and cursor early close") @MethodSource("databases")
  void distinctAndEarlyClose(Fixture fixture) throws Exception {
    try (var session = connector(fixture.settings.databaseType()).open(fixture.settings, fixture.password, 1)) {
      var object = session.objects().stream().filter(value -> value.name().equals("players")).findFirst().orElseThrow();
      var request = new ReadRequest(object.namespace(), "players", List.of("name"), List.of(new Filter("game_key", Operator.EQ, "alpha")), List.of(), 1,
          new Aggregation(List.of(), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_DISTINCT, "name"))));
      if (fixture.settings.databaseType() == ConnectorType.ELASTICSEARCH)
        assertThatThrownBy(() -> session.openCursor(request)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("近似");
      else assertThat(new java.math.BigDecimal(session.read(request).rows().get(0).get(Aggregation.alias(0)).toString())).isEqualByComparingTo("2");
      for (int i = 0; i < 5; i++) try (var cursor = session.openCursor(new ReadRequest(object.namespace(), "players", List.of("name"), List.of(), List.of(), 1))) {
        assertThat(cursor.next()).isNotNull();
      }
      assertThat(session.probe().success()).isTrue();
    }
  }
}
