package com.gmweb.datasource.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.SourceReadFailure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@EnabledIfEnvironmentVariable(named = "GM_EQ_JDBC_DDL", matches = ".+")
class JdbcPreviewSchemaIntegrationTest {
  enum Role { PROJECTED, FILTER_ONLY, SORT_ONLY, AGGREGATE }

  record Fixture(ConnectionSettings settings, String readerFile, String adminUser, String adminFile) {
    @Override public String toString() { return settings.databaseType().name(); }

    String url() {
      String address = settings.host() + ":" + settings.port() + "/" + settings.databaseName();
      return switch (settings.databaseType()) {
        case MYSQL -> "jdbc:mysql://" + address + "?sslMode=DISABLED&allowPublicKeyRetrieval=true";
        case TIMESCALEDB -> "jdbc:postgresql://" + address + "?sslmode=disable";
        case CLICKHOUSE -> "jdbc:clickhouse:http://" + address;
        default -> throw new IllegalArgumentException("JDBC fixture required");
      };
    }
  }

  static Stream<Fixture> fixtures() throws Exception {
    Path source = Path.of(System.getenv("GM_EQ_JDBC_DDL"));
    var fixtures = new ArrayList<Fixture>();
    for (JsonNode row : new ObjectMapper().readTree(Files.readString(source))) {
      var type = ConnectorType.valueOf(row.path("databaseType").asText());
      var settings = new ConnectionSettings(type, row.path("host").asText(), row.path("port").asInt(),
          row.path("databaseName").asText(), row.path("username").asText(), null, false,
          row.path("allowPublicKeyRetrieval").asBoolean(), null, 10);
      fixtures.add(new Fixture(settings, row.path("passwordFile").asText(), row.path("adminUsername").asText(),
          row.path("adminPasswordFile").asText()));
    }
    assertThat(fixtures).extracting(fixture -> fixture.settings().databaseType())
        .containsExactlyInAnyOrder(ConnectorType.MYSQL, ConnectorType.TIMESCALEDB, ConnectorType.CLICKHOUSE);
    return fixtures.stream();
  }

  static Stream<Arguments> cases() throws Exception {
    return fixtures().flatMap(fixture -> Stream.of(Role.values()).map(role -> Arguments.of(fixture, role)));
  }

  static Stream<Fixture> transactionalSources() throws Exception {
    return fixtures().filter(fixture -> fixture.settings().databaseType() != ConnectorType.CLICKHOUSE);
  }

  @Test void clickHouseKeepsTheReadOnlyProfileAndRecoversAfterAQueryTimeout() throws Exception {
    var fixture = fixtures().filter(row -> row.settings().databaseType() == ConnectorType.CLICKHOUSE)
        .findFirst().orElseThrow();
    var settings = fixture.settings();
    var bounded = new ConnectionSettings(ConnectorType.CLICKHOUSE, settings.host(), settings.port(),
        settings.databaseName(), settings.username(), null, false, false, null, 1);
    String view = "eq_timeout_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    String qualified = settings.databaseName() + "." + view;
    try (var admin = DriverManager.getConnection(fixture.url(), fixture.adminUser(), secret(fixture.adminFile()));
        var ddl = admin.createStatement();
        var session = new JdbcConnector(ConnectorType.CLICKHOUSE).open(bounded, secret(fixture.readerFile()), 1L)) {
      ddl.execute("CREATE VIEW " + qualified + " AS SELECT sleep(2.0) AS wait_marker");
      try {
        assertThat(session.probe().success()).isTrue();
        var request = new ReadRequest(settings.databaseName(), view, List.of("wait_marker"), List.of(), List.of(), 1);
        var inspected = session.fields(settings.databaseName(), view);
        assertThatThrownBy(() -> session.readPreview(request, inspected)).isInstanceOfSatisfying(Exception.class, failure ->
            assertThat(SourceReadFailure.safe(failure)).isInstanceOfSatisfying(SourceReadFailure.class, safe ->
                assertThat(safe.reason()).isEqualTo(SourceReadFailure.Reason.TIMEOUT)));

        var fresh = new ReadRequest(settings.databaseName(), "players", List.of("id"), List.of(), List.of(new Sort("id", false)), 1);
        assertThat(session.read(fresh).rows()).hasSize(1);
      } finally {
        ddl.execute("DROP VIEW " + qualified);
      }
    }
  }

  @ParameterizedTest(name = "{0}: changed {1} input is rejected before delivering a preview")
  @MethodSource("cases")
  void rejectsChangedSourceFieldUntilInspectedAgain(Fixture fixture, Role role) throws Exception {
    var settings = fixture.settings();
    var type = settings.databaseType();
    String namespace = type == ConnectorType.TIMESCALEDB ? "public" : settings.databaseName();
    String table = "eq_ddl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    String qualified = namespace + "." + table;
    String create = type == ConnectorType.CLICKHOUSE
        ? "CREATE TABLE " + qualified + " (id Int32, amount Nullable(Int32)) ENGINE=MergeTree ORDER BY id"
        : "CREATE TABLE " + qualified + " (id INT PRIMARY KEY, amount INT NULL)";
    String change = switch (type) {
      case MYSQL -> " MODIFY COLUMN amount VARCHAR(20) NULL";
      case TIMESCALEDB -> " ALTER COLUMN amount TYPE VARCHAR(20) USING CAST(amount AS VARCHAR(20))";
      case CLICKHOUSE -> " MODIFY COLUMN amount Nullable(String)";
      default -> throw new IllegalArgumentException("JDBC fixture required");
    };
    var request = new ReadRequest(namespace, table, List.of(role == Role.PROJECTED ? "amount" : "id"),
        role == Role.FILTER_ONLY ? List.of(new Filter("amount", Operator.IS_NULL, null)) : List.of(),
        role == Role.SORT_ONLY ? List.of(new Sort("amount", false)) : List.of(), 10,
        role == Role.AGGREGATE ? new Aggregation(List.of(),
            List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_NON_NULL, "amount"))) : null);

    try (var admin = DriverManager.getConnection(fixture.url(), fixture.adminUser(), secret(fixture.adminFile()));
        var ddl = admin.createStatement();
        var session = new JdbcConnector(type).open(settings, secret(fixture.readerFile()), 1L)) {
      ddl.execute(create);
      if (type == ConnectorType.TIMESCALEDB) ddl.execute("GRANT SELECT ON " + qualified + " TO gm_reader");
      ddl.execute("INSERT INTO " + qualified + " VALUES (1, 2)");
      var inspected = session.fields(namespace, table);
      assertThat(inspected.stream().filter(field -> field.name().equals("amount")).findFirst().orElseThrow().type())
          .isEqualTo(ValueType.INTEGER);
      assertThat(session.readPreview(request, inspected).rows()).hasSize(role == Role.FILTER_ONLY ? 0 : 1);

      ddl.execute("ALTER TABLE " + qualified + change);
      assertThatThrownBy(() -> session.readPreview(request, inspected))
          .isInstanceOfSatisfying(SourceReadFailure.class, failure ->
              assertThat(failure.reason()).isEqualTo(SourceReadFailure.Reason.SCHEMA_DRIFT));

      var fresh = session.fields(namespace, table);
      assertThat(fresh.stream().filter(field -> field.name().equals("amount")).findFirst().orElseThrow().type())
          .isEqualTo(ValueType.STRING);
      var result = session.readPreview(request, fresh);
      if (role == Role.PROJECTED)
        assertThat(result.rows()).containsExactly(Map.of("amount", "2"));
      else if (role == Role.FILTER_ONLY)
        assertThat(result.rows()).isEmpty();
      else
        assertThat(result.rows()).hasSize(1);
    }
  }

  @ParameterizedTest(name = "{0}: metadata probe holds the relation through the preview transaction")
  @MethodSource("transactionalSources")
  void zeroRowProbeBlocksDdlUntilReadTransactionEnds(Fixture fixture) throws Exception {
    var settings = fixture.settings();
    boolean mysql = settings.databaseType() == ConnectorType.MYSQL;
    String namespace = mysql ? settings.databaseName() : "public";
    String table = "eq_ddl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    String qualified = namespace + "." + table;
    try (var admin = DriverManager.getConnection(fixture.url(), fixture.adminUser(), secret(fixture.adminFile()));
        var ddl = admin.createStatement();
        var reader = DriverManager.getConnection(fixture.url(), settings.username(), secret(fixture.readerFile()))) {
      ddl.execute("CREATE TABLE " + qualified + " (id INT PRIMARY KEY)");
      if (!mysql) ddl.execute("GRANT SELECT ON " + qualified + " TO gm_reader");
      reader.setReadOnly(true);
      reader.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
      reader.setAutoCommit(false);
      try (var statement = reader.createStatement();
          var empty = statement.executeQuery("SELECT id FROM " + qualified + " WHERE 1=0")) {
        assertThat(empty.next()).isFalse();
      }

      ddl.execute(mysql ? "SET SESSION lock_wait_timeout=1" : "SET lock_timeout='500ms'");
      assertThatThrownBy(() -> ddl.execute("ALTER TABLE " + qualified + " ADD COLUMN extra INT"))
          .isInstanceOfSatisfying(SQLException.class, failure -> {
            if (mysql) assertThat(failure.getErrorCode()).isEqualTo(1205);
            else assertThat(failure.getSQLState()).isEqualTo("55P03");
          });
      reader.rollback();
      ddl.execute("ALTER TABLE " + qualified + " ADD COLUMN extra INT");
    }
  }

  private static String secret(String file) throws Exception {
    return Files.readString(Path.of(file)).trim();
  }
}
