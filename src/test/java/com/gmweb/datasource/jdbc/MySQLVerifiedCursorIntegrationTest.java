package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * H05-VERIFIED-CURSOR-IMPLEMENTATION / F + FIXTURE-OWNERSHIP-01: the real Connector/J evidence of
 * the verified open, against one exclusively ACQUIRED fixture schema and account of the shared
 * local MySQL container. The fixture owner creates with plain CREATE (no pre-emptive DROP), so a
 * name collision refuses while foreign resources stay untouched; ownership is registered per
 * confirmed creation and release drops exactly those resources. fields → openVerifiedCursor →
 * read runs on the same frozen evidence; afterwards the fixture's own DECIMAL column is ALTERed
 * and the stale evidence must trigger the stable sanitized MULTI_TARGET_SCHEMA_DRIFT before any
 * row is delivered. The collision evidence (marker schema + account, refused second acquisition,
 * preserved identity/auth/grant, precise cleanup by this run's own owner) is @Order(1).
 * No Spring context, no export, no other databases. Environment problems fail loudly instead of
 * silently skipping. Credentials never appear in logs or reports.
 *
 * <p>H06-BOUNDED-JOIN-EXECUTION / R6: each delivery acquires its own exclusive fixture identity,
 * so this slice registers the {@code h06_join_exec_d06} schema and account instead of reusing the
 * H05 names; the endpoint and the admin secret file still arrive through the same environment
 * variables.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GMWEB_H05_CURSOR_MYSQL_ADMIN_FILE", matches = ".+")
class MySQLVerifiedCursorIntegrationTest {
  static final String SCHEMA = "h06_join_exec_d06";
  static final String TABLE = "cursor_probe";
  static final String FIXTURE_USER = "h06_exec_d06";
  static final String HOST = System.getenv().getOrDefault("GMWEB_H05_CURSOR_MYSQL_HOST", "127.0.0.1");
  static final int PORT = Integer.parseInt(System.getenv().getOrDefault("GMWEB_H05_CURSOR_MYSQL_PORT", "57649"));
  static final Path ADMIN_FILE = Path.of(System.getenv().getOrDefault("GMWEB_H05_CURSOR_MYSQL_ADMIN_FILE", ""));
  static final String OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=10000&socketTimeout=30000";

  static String adminPassword;
  static String fixturePassword;
  static MySQLFixtureOwner owner;
  static MySQLFixtureOwner clashOwner; // owned by the collision test; AfterAll repeats its release safely
  static HikariDataSource pool;
  static JdbcSession session;
  static List<Field> described;
  static List<Field> expected;
  static ReadRequest request;

  @BeforeAll
  static void prepareExclusiveFixture() throws Exception {
    assertThat(Files.exists(ADMIN_FILE)).as("缺少本机 MySQL 管理凭据文件 %s：复用健康容器前必须提供", ADMIN_FILE).isTrue();
    adminPassword = Files.readString(ADMIN_FILE, StandardCharsets.UTF_8).trim();
    awaitMySql();
    fixturePassword = HexFormat.of().formatHex(randomToken());
    // Exclusive acquisition: plain CREATE, no pre-emptive DROP; a collision refuses loudly and
    // leaves the foreign resource untouched; every confirmed creation registers ownership.
    owner = new MySQLFixtureOwner();
    try (Connection admin = DriverManager.getConnection(adminUrl(), "root", adminPassword);
        Statement ddl = admin.createStatement()) {
      owner.createDatabase(ddl, SCHEMA);
      owner.createUser(ddl, FIXTURE_USER, "%", fixturePassword);
      owner.grantAllOnSchema(ddl, SCHEMA, FIXTURE_USER, "%");
      ddl.execute("CREATE TABLE " + SCHEMA + "." + TABLE + " (id BIGINT PRIMARY KEY, amount DECIMAL(12,4) NULL,"
          + " views BIGINT UNSIGNED NULL, note VARCHAR(50) NULL, region VARCHAR(20) NOT NULL)");
      try (Statement seed = admin.createStatement()) {
        seed.execute("INSERT INTO " + SCHEMA + "." + TABLE + " VALUES "
            + "(1, 12.5000, 18446744073709551615, 'alpha', 'r1'),"
            + "(2, NULL, 42, '', 'r1'),"
            + "(3, 0.0001, NULL, NULL, 'r2')");
      }
    }
    pool = new HikariDataSource();
    pool.setJdbcUrl("jdbc:mysql://" + HOST + ":" + PORT + "/" + SCHEMA + OPTIONS);
    pool.setUsername(FIXTURE_USER);
    pool.setPassword(fixturePassword);
    pool.setMaximumPoolSize(2);
    session = new JdbcSession(ConnectorType.MYSQL,
        new ConnectionSettings(ConnectorType.MYSQL, HOST, PORT, SCHEMA, FIXTURE_USER, null, false, true, null, 10),
        pool);
    described = session.fields(SCHEMA, TABLE); // the one real fields() call of this slice
    expected = new ArrayList<>(described.stream()
        .filter(field -> List.of("id", "amount", "views", "note").contains(field.name())).toList());
    // The hidden sort column note is explicitly added to the SELECT projection (design §1.2);
    // the predicate column region stays unprojected.
    request = new ReadRequest(SCHEMA, TABLE, List.of("id", "amount", "views", "note"),
        List.of(new Filter("region", Operator.EQ, "r1")), List.of(new Sort("note", false)), 50);
  }

  private static byte[] randomToken() {
    byte[] token = new byte[24];
    new SecureRandom().nextBytes(token);
    return token;
  }

  private static String adminUrl() { return "jdbc:mysql://" + HOST + ":" + PORT + "/" + OPTIONS; }

  /** Bounded readiness gate; the container is already healthy, this only proves the real endpoint. */
  private static void awaitMySql() throws Exception {
    Instant deadline = Instant.now().plusSeconds(30);
    SQLException last = null;
    while (Instant.now().isBefore(deadline)) {
      try (Connection ignored = DriverManager.getConnection(adminUrl(), "root", adminPassword)) { return; }
      catch (SQLException attempt) { last = attempt; Thread.sleep(250); }
    }
    throw new IllegalStateException("MySQL 端点 30 秒内不可用，环境准备受阻", last);
  }

  private static void executeFixtureSql(String sql) throws SQLException {
    try (Connection fixture = DriverManager.getConnection(pool.getJdbcUrl(), FIXTURE_USER, fixturePassword);
        Statement statement = fixture.createStatement()) {
      statement.execute(sql);
    }
  }

  private static boolean schemaExists(Statement ddl, String name) throws SQLException {
    try (ResultSet rows = ddl.executeQuery(
        "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = '" + name + "'")) {
      return rows.next();
    }
  }

  private static Connection connectAs(String schema, String user, String password) throws SQLException {
    return DriverManager.getConnection("jdbc:mysql://" + HOST + ":" + PORT + "/" + schema + OPTIONS, user, password);
  }

  /**
   * Real collision evidence: this run's own owner first creates the colliding marker schema and
   * account, so nothing outside this run is ever touched; a second exclusive acquisition must
   * refuse while the marker keeps its identity, authentication and grant; cleanup stays precise.
   */
  @Test
  @Order(1)
  void collisionRefusalKeepsForeignSchemaAndAccountIntact() throws Exception {
    String clashSchema = SCHEMA + "_clash";
    String clashUser = FIXTURE_USER + "_clash";
    String clashPassword = HexFormat.of().formatHex(randomToken());
    clashOwner = new MySQLFixtureOwner();
    try (Connection admin = DriverManager.getConnection(adminUrl(), "root", adminPassword);
        Statement ddl = admin.createStatement()) {
      clashOwner.createDatabase(ddl, clashSchema);
      clashOwner.createUser(ddl, clashUser, "%", clashPassword);
      clashOwner.grantAllOnSchema(ddl, clashSchema, clashUser, "%");
      assertThat(schemaExists(ddl, clashSchema)).as("碰撞 marker 预创建成功").isTrue();
      try (Connection claimed = connectAs(clashSchema, clashUser, clashPassword);
          Statement probe = claimed.createStatement()) {
        probe.execute("SELECT 1"); // the account authenticates before the refusal attempt
      }

      MySQLFixtureOwner contender = new MySQLFixtureOwner();
      assertThatThrownBy(() -> contender.createDatabase(ddl, clashSchema))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("已存在");
      assertThatThrownBy(() -> contender.createUser(ddl, clashUser, "%", HexFormat.of().formatHex(randomToken())))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("已存在");
      assertThat(contender.ownedIdentities()).as("碰撞者不取得所有权").isEmpty();
      assertThat(schemaExists(ddl, clashSchema)).as("拒绝后 marker schema 保持原样").isTrue();
      try (Connection claimed = connectAs(clashSchema, clashUser, clashPassword);
          Statement probe = claimed.createStatement();
          ResultSet grants = probe.executeQuery("SHOW GRANTS FOR CURRENT_USER()")) {
        boolean schemaGrantFound = false;
        while (grants.next())
          if (grants.getString(1).contains("ALL PRIVILEGES") && grants.getString(1).contains(clashSchema))
            schemaGrantFound = true;
        assertThat(schemaGrantFound).as("拒绝后账号认证与授权保持").isTrue();
      }
      contender.release(ddl); // a refusing acquirer owns nothing and must clean nothing
      assertThat(schemaExists(ddl, clashSchema)).as("无所有权者清理不删除他方资源").isTrue();

      clashOwner.release(ddl); // precise release of exactly what this run's owner created
      assertThat(schemaExists(ddl, clashSchema)).as("自有 marker 精确清理").isFalse();
    }
  }

  @Test
  @Order(2)
  void sameFrozenEvidenceOpensVerifiesAndReadsRealValues() throws Exception {
    AtomicBoolean cancelled = new AtomicBoolean(false);
    QueryCursor cursor = session.openVerifiedCursor(request, described, expected,
        () -> { if (cancelled.get()) throw new IllegalStateException("cancelled"); });
    assertThat(cursor.fields()).extracting(Field::name).containsExactly("id", "amount", "views", "note");

    Map<String, Object> emptyNote = cursor.next();
    assertThat(emptyNote)
        .containsEntry("id", 2L)
        .containsEntry("amount", null)
        .containsEntry("views", "42")
        .containsEntry("note", ""); // SQL empty string stays distinct from SQL NULL
    Map<String, Object> alpha = cursor.next();
    assertThat(alpha)
        .containsEntry("id", 1L)
        .containsEntry("amount", "12.5000") // driver scale preserved by the shared DECIMAL rule
        .containsEntry("views", "18446744073709551615") // BIGINT UNSIGNED stays a plain decimal string
        .containsEntry("note", "alpha");
    assertThat(cursor.next()).isNull();
    assertThat(cursor.fields().stream().map(Field::name)).doesNotContain("region"); // predicate-only column never read
    cursor.close();
  }

  @Test
  @Order(3)
  void staleEvidenceAfterRealAlterTriggersSchemaDriftWithoutDeliveringRows() throws Exception {
    executeFixtureSql("ALTER TABLE " + SCHEMA + "." + TABLE + " MODIFY amount DECIMAL(12,6) NULL");
    assertThatThrownBy(() -> session.openVerifiedCursor(request, described, expected, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(VerifiedCursorException.Reason.SCHEMA_DRIFT);
          assertThat(failure.code()).isEqualTo("MULTI_TARGET_SCHEMA_DRIFT");
          assertThat(failure.rowQueryDispatched()).isTrue();
          assertThat(failure.getMessage()).isEqualTo("目标物理结构已变化，结果不完整");
          assertThat(failure.getMessage()).doesNotContain("cursor_probe").doesNotContain("SELECT").doesNotContain("12,6");
        });
    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).as("漂移打开不得泄漏连接").isZero();
  }

  @Test
  @Order(4)
  void freshEvidenceAfterTheSameAlterOpensAndKeepsTheNewScale() throws Exception {
    List<Field> fresh = session.fields(SCHEMA, TABLE);
    List<Field> freshExpected = fresh.stream()
        .filter(field -> List.of("id", "amount", "views", "note").contains(field.name())).toList();
    QueryCursor cursor = session.openVerifiedCursor(request, fresh, freshExpected, null);
    Map<String, Object> first = cursor.next();
    assertThat(first)
        .containsEntry("id", 2L)
        .containsEntry("amount", null)
        .containsEntry("views", "42")
        .containsEntry("note", "");
    Map<String, Object> second = cursor.next();
    assertThat(second)
        .containsEntry("amount", "12.500000") // the new DECIMAL(12,6) scale is preserved verbatim
        .containsEntry("id", 1L)
        .containsEntry("views", "18446744073709551615");
    assertThat(cursor.next()).isNull();
    cursor.close();
  }

  @AfterAll
  static void releaseFixture() throws Exception {
    Exception failure = null;
    try {
      if (pool != null) pool.close();
    } catch (Exception closeFailure) { failure = closeFailure; }
    // Only confirmed-owned resources are ever dropped; a prepare that failed before acquiring
    // anything leaves both owners empty and sends no destructive statement at all.
    try (Connection admin = DriverManager.getConnection(adminUrl(), "root", adminPassword);
        Statement ddl = admin.createStatement()) {
      if (clashOwner != null) clashOwner.release(ddl); // repeat-safe after the test-level release
      if (owner != null) owner.release(ddl);
    } catch (Exception dropFailure) {
      if (failure != null) dropFailure.addSuppressed(failure);
      throw dropFailure;
    }
    if (failure != null) throw failure;
  }
}
