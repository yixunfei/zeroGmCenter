package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.gmweb.model.ApprovalInstantJdbcType;
import com.gmweb.model.ExportJob;
import com.gmweb.repo.ExportJobApprovalSql;
import com.gmweb.repo.ExportJobApprovalStore;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Real MySQL overlap gate; rejected sessions must not read or rewrite approval instants. */
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class LegacyExportApprovalTimezoneMysqlTest {
  private static final List<String> COLUMNS = List.of(
      "approval_decided_at", "approval_valid_until", "approval_expired_at");
  private static final Instant FIRST = Instant.parse("2025-11-02T05:30:00.123456Z");
  private static final Instant SECOND = Instant.parse("2025-11-02T06:30:00.123456Z");
  private static String adminUrl;
  private static String user;
  private static String password;
  private static String schema;
  private static SessionFactory factory;

  @BeforeAll
  static void createSchema() throws Exception {
    JsonNode descriptor = new ObjectMapper().readTree(
        Files.readString(Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    user = descriptor.path("username").asText();
    password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "H20_LR02_D04_" + UUID.randomUUID().toString().replace("-", "");
    try (Connection connection = connect(adminUrl); Statement statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    var registry = new StandardServiceRegistryBuilder()
        .applySetting("hibernate.dialect", "org.hibernate.dialect.MySQLDialect")
        .applySetting("hibernate.boot.allow_jdbc_metadata_access", false).build();
    factory = new MetadataSources(registry).addAnnotatedClass(ExportJob.class)
        .buildMetadata().buildSessionFactory();
    try (Connection connection = open("+00:00")) {
      new JdbcTemplate(new SingleConnectionDataSource(connection, true)).execute(
          "CREATE TABLE export_jobs(id BIGINT PRIMARY KEY,tenant_id BIGINT,query_key VARCHAR(160),"
              + "query_json VARCHAR(8000),format VARCHAR(10),status VARCHAR(20),requested_by VARCHAR(100),"
              + "approved_by VARCHAR(100),approval_state VARCHAR(20),approval_decided_at TIMESTAMP(6) NULL,"
              + "approval_valid_until TIMESTAMP(6) NULL,approval_expired_at TIMESTAMP(6) NULL,row_count INT DEFAULT 0,"
              + "object_key VARCHAR(500),watermark VARCHAR(160),download_token VARCHAR(160),token_expires_at TIMESTAMP(6) NULL,"
              + "download_count INT DEFAULT 0,failure_reason VARCHAR(1000),request_key VARCHAR(190),request_hash VARCHAR(128),"
              + "created_at TIMESTAMP(6) NULL,updated_at TIMESTAMP(6) NULL,artifact_facts_id BIGINT NULL)");
      new JdbcTemplate(new SingleConnectionDataSource(connection, true)).execute(
          "CREATE TABLE audit_logs(id BIGINT PRIMARY KEY AUTO_INCREMENT,tenant_id BIGINT NOT NULL)");
    } catch (Throwable failure) {
      dropSchema();
      throw failure;
    }
  }

  @AfterAll
  static void closeAndDropSchema() throws Exception {
    try {
      if (factory != null) factory.close();
    } finally {
      dropSchema();
    }
  }

  @Test
  void utcControlPreservesThreeFieldsAcrossJdbcJpaJsonAndOrdinarySave() throws Exception {
    long id = 0;
    for (Instant instant : List.of(FIRST, SECOND)) {
      id = seed(id + 1, instant);
      Map<String, Long> before = truth(id);
      assertThat(before.values()).containsExactly(epochMicros(instant), epochMicros(instant),
          epochMicros(instant));
      try (Connection connection = open("+00:00")) {
        new ApprovalInstantJdbcType().requireSupportedSession(connection);
        assertProjection(connection, id, before);
        ExportJob managed = verifyJpaAndOrdinarySave(connection, id, before);
        assertJson(managed, before);
      }
      assertThat(truth(id)).containsExactlyInAnyOrderEntriesOf(before);
      try (Connection connection = open("+00:00")) {
        assertProjection(connection, id, before);
      }
    }
  }

  @Test
  void ambiguousNewYorkSessionsRejectBothOverlapEpochsWithoutBusinessWrites() throws Exception {
    long firstId = seed(10, FIRST);
    long secondId = seed(11, SECOND);
    Map<Long, Map<String, Long>> overlapTruth = Map.of(firstId, truth(firstId), secondId, truth(secondId));
    long decisionId = seedDecision(12, FIRST);
    long claimId = seed(13, SECOND);
    try (Connection connection = open("+00:00")) {
      template(connection).update("UPDATE export_jobs SET approval_valid_until=NULL WHERE id=?", claimId);
    }
    List<Map<String, Object>> before = List.of(rowFacts(decisionId), rowFacts(claimId));
    int auditBefore = auditCount();
    assertThat(overlapTruth.values()).containsExactlyInAnyOrder(Map.ofEntries(
        Map.entry("approval_decided_at", epochMicros(FIRST)),
        Map.entry("approval_valid_until", epochMicros(FIRST)),
        Map.entry("approval_expired_at", epochMicros(FIRST))), Map.ofEntries(
        Map.entry("approval_decided_at", epochMicros(SECOND)),
        Map.entry("approval_valid_until", epochMicros(SECOND)),
        Map.entry("approval_expired_at", epochMicros(SECOND))));
    for (long id : List.of(firstId, secondId)) {
      try (Connection connection = open("America/New_York")) {
        assertThat(queryString(connection, "SELECT @@session.time_zone")).isEqualTo("America/New_York");
        assertRejected(() -> new ApprovalInstantJdbcType().requireSupportedSession(connection));
        assertRejected(() -> approvalSql(connection).decide(1, decisionId, "approver", true));
        assertRejected(() -> approvalSql(connection).claim(1, claimId));
        assertThat(rowFacts(decisionId)).containsExactlyInAnyOrderEntriesOf(before.get(0));
        assertThat(rowFacts(claimId)).containsExactlyInAnyOrderEntriesOf(before.get(1));
        assertThat(auditCount()).isEqualTo(auditBefore);
        for (String column : COLUMNS) {
          assertRejected(() -> approvalSql(connection).approvalInstant(
              queryOne(connection, column, id), column));
        }
        try (var session = factory.withOptions().connection(connection).openSession()) {
          session.beginTransaction();
          assertRejected(() -> session.get(ExportJob.class, id));
          session.getTransaction().rollback();
        }
        assertThat(truth(id)).containsExactlyInAnyOrderEntriesOf(overlapTruth.get(id));
      }
    }
    try (Connection connection = open("+00:00")) {
      assertThat(approvalSql(connection).decide(1, decisionId, "approver", true)).isEqualTo(1);
      assertThat(approvalSql(connection).claim(1, claimId)).isEqualTo(1);
    }
    assertThat(scalar(decisionId, "status")).isEqualTo("PENDING");
    assertThat(scalar(decisionId, "approval_state")).isEqualTo("APPROVED");
    assertThat(scalar(decisionId, "approved_by")).isEqualTo("approver");
    assertThat(scalar(claimId, "status")).isEqualTo("RUNNING");
  }

  private static ExportJob verifyJpaAndOrdinarySave(Connection connection, long id,
      Map<String, Long> expected) throws Exception {
    try (var session = factory.withOptions().connection(connection).openSession()) {
      var transaction = session.beginTransaction();
      ExportJob job = session.get(ExportJob.class, id);
      assertEntity(job, expected);
      job.setRowCount(7);
      session.flush();
      transaction.commit();
      return job;
    }
  }

  private static void assertProjection(Connection connection, long id, Map<String, Long> expected)
      throws Exception {
    ExportJobApprovalStore store = new ExportJobApprovalStore(template(connection), approvalSql(connection));
    var candidate = store.lockExpiryCandidate(1, id).orElseThrow();
    assertEpoch(candidate.decidedAt(), expected.get("approval_decided_at"));
    assertEpoch(candidate.validUntil(), expected.get("approval_valid_until"));
    assertEntity(store.locked(1, id).orElseThrow(), expected);
  }

  private static void assertEntity(ExportJob job, Map<String, Long> expected) {
    assertEpoch(job.getApprovalDecidedAt(), expected.get("approval_decided_at"));
    assertEpoch(job.getApprovalValidUntil(), expected.get("approval_valid_until"));
    assertEpoch(job.getApprovalExpiredAt(), expected.get("approval_expired_at"));
  }

  private static void assertJson(ExportJob job, Map<String, Long> expected) throws Exception {
    ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    JsonNode json = mapper.readTree(mapper.writeValueAsString(job));
    assertThat(epochMicros(Instant.parse(json.path("approvalDecidedAt").asText())))
        .isEqualTo(expected.get("approval_decided_at"));
    assertThat(epochMicros(Instant.parse(json.path("approvalValidUntil").asText())))
        .isEqualTo(expected.get("approval_valid_until"));
    assertThat(epochMicros(Instant.parse(json.path("approvalExpiredAt").asText())))
        .isEqualTo(expected.get("approval_expired_at"));
  }

  private static void assertRejected(ThrowingCall action) {
    Throwable failure = catchThrowable(action::run);
    assertThat(failure).as("non-fixed-offset session must be rejected").isNotNull();
    List<String> messages = new ArrayList<>();
    for (Throwable cursor = failure; cursor != null; cursor = cursor.getCause()) {
      messages.add(String.valueOf(cursor.getMessage()));
    }
    assertThat(messages).anySatisfy(message -> assertThat(message)
        .contains("America/New_York").contains("fixed offset").contains("ambiguous"));
  }

  private static long seed(long id, Instant value) throws Exception {
    try (Connection connection = open("+00:00")) {
      JdbcTemplate jdbc = template(connection);
      jdbc.update("DELETE FROM export_jobs WHERE id=?", id);
      jdbc.update("INSERT INTO export_jobs(id,tenant_id,query_key,format,status,requested_by,"
          + "approval_state,approval_decided_at,approval_valid_until,approval_expired_at,created_at,updated_at)"
          + " VALUES(?,1,'probe','CSV','PENDING','owner','APPROVED',FROM_UNIXTIME(?),FROM_UNIXTIME(?),"
          + "FROM_UNIXTIME(?),CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
          id, decimalSeconds(value), decimalSeconds(value), decimalSeconds(value));
    }
    return id;
  }

  private static long seedDecision(long id, Instant value) throws Exception {
    seed(id, value);
    try (Connection connection = open("+00:00")) {
      template(connection).update("UPDATE export_jobs SET status='PENDING_APPROVAL',"
          + "approval_state='PENDING' WHERE id=?", id);
    }
    return id;
  }

  private static Connection open(String zone) throws Exception {
    String url = adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2");
    Connection connection = connect(url);
    try {
      JdbcTemplate jdbc = template(connection);
      jdbc.execute("SET SESSION time_zone='" + zone + "'");
      jdbc.setQueryTimeout(15);
      assertThat(queryString(connection, "SELECT @@session.time_zone")).isEqualTo(zone);
      return connection;
    } catch (Throwable failure) {
      connection.close();
      throw failure;
    }
  }

  private static Connection connect(String url) throws SQLException {
    return DriverManager.getConnection(url, user, password);
  }

  private static ExportJobApprovalSql approvalSql(Connection connection) {
    return new ExportJobApprovalSql(template(connection), factory,
        new LegacyExportApprovalValidityConfig("3600"));
  }

  private static JdbcTemplate template(Connection connection) {
    JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    jdbc.setQueryTimeout(15);
    return jdbc;
  }

  private static ResultSet queryOne(Connection connection, String column, long id) throws Exception {
    PreparedStatement statement = connection.prepareStatement("SELECT " + column + " FROM export_jobs WHERE id=?");
    statement.setQueryTimeout(15);
    statement.setLong(1, id);
    ResultSet result = statement.executeQuery();
    try {
      assertThat(result.next()).isTrue();
      return result;
    } catch (Throwable failure) {
      result.close();
      statement.close();
      throw failure;
    }
  }

  private static Map<String, Long> truth(long id) throws Exception {
    try (Connection connection = open("+00:00")) {
      Map<String, Long> result = new LinkedHashMap<>();
      for (String column : COLUMNS) {
        result.put(column, queryLong(connection, "SELECT CAST(ROUND(UNIX_TIMESTAMP(" + column
            + ")*1000000) AS SIGNED) FROM export_jobs WHERE id=" + id));
      }
      return result;
    }
  }

  private static Map<String, Object> rowFacts(long id) throws Exception {
    try (Connection connection = open("+00:00")) {
      String columns = String.join(",", COLUMNS);
      return template(connection).queryForMap("SELECT status,approval_state,approved_by," + columns
          + ",CAST(ROUND(UNIX_TIMESTAMP(approval_decided_at)*1000000) AS SIGNED) decided_us,"
          + "CAST(ROUND(UNIX_TIMESTAMP(approval_valid_until)*1000000) AS SIGNED) valid_us,"
          + "CAST(ROUND(UNIX_TIMESTAMP(approval_expired_at)*1000000) AS SIGNED) expired_us "
          + "FROM export_jobs WHERE id=?", id);
    }
  }

  private static int auditCount() throws Exception {
    try (Connection connection = open("+00:00")) {
      return template(connection).queryForObject("SELECT COUNT(*) FROM audit_logs", Integer.class)
          .intValue();
    }
  }

  private static String scalar(long id, String column) throws Exception {
    try (Connection connection = open("+00:00")) {
      return template(connection).queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?",
          String.class, id);
    }
  }

  private static long queryLong(Connection connection, String sql) throws Exception {
    try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
      assertThat(result.next()).isTrue();
      return result.getLong(1);
    }
  }

  private static String queryString(Connection connection, String sql) throws Exception {
    try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
      assertThat(result.next()).isTrue();
      return result.getString(1);
    }
  }

  private static void assertEpoch(Instant value, long expected) {
    assertThat(epochMicros(value)).isEqualTo(expected);
  }

  private static long epochMicros(Instant value) {
    return value.getEpochSecond() * 1_000_000L + value.getNano() / 1_000L;
  }

  private static BigDecimal decimalSeconds(Instant value) {
    return BigDecimal.valueOf(epochMicros(value), 6);
  }

  private static void dropSchema() throws Exception {
    if (schema == null) return;
    try (Connection connection = connect(adminUrl); Statement statement = connection.createStatement()) {
      statement.execute("DROP SCHEMA IF EXISTS `" + schema + "`");
      try (PreparedStatement query = connection.prepareStatement(
          "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?")) {
        query.setString(1, schema);
        try (ResultSet result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getInt(1)).isZero();
        }
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }
}
