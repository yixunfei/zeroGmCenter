package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.questions.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.testsupport.MysqlApprovalUserFixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * MySQL 受理有限场景（H20-ADMISSION-WIRING-TX-EVIDENCE-01）：真实 MySQL 上回答两件事——
 * （1）uq_dataset_job_request 唯一约束：夹具仅模拟旧视图漏读已提交锚（一次性
 * doReturn(Optional.empty()).doCallRealMethod()），INSERT 真实撞小写约束名
 * uq_dataset_job_request、受理事务真实回滚、门面新事务真实重查：同指纹复用、异指纹
 * 受控 409 不覆盖；（2）P-2 方言：pending-ttl-seconds 配置后 DATE_ADD 截止值在真实
 * MySQL DB 时钟下非 NULL 且正向。不做吞吐/压力测试。MySQL REPEATABLE READ 双事务
 * 交错为设计推演（R5 §7.2），本类不宣称已实测交错。
 *
 * <p>Use GM_PLATFORM_MYSQL to select a dedicated MySQL test instance.
 */
@SpringBootTest(properties = {
    "app.worker.scheduling.enabled=false",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096",
    "app.platform.export.approval.pending-ttl-seconds=3600",
    "spring.jpa.hibernate.ddl-auto=validate"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(AdmissionRepositoryProbe.Configuration.class)
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class ExportAdmissionMysqlTest {
  static final String SCHEMA = "H20_AW_D02_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  private static boolean fixtureGranted;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws Exception {
    var descriptor = Path.of(System.getenv("GM_PLATFORM_MYSQL"));
    if (!Files.exists(descriptor)) {
      throw new IllegalStateException("MySQL descriptor JSON 不存在: " + descriptor);
    }
    var node = com.fasterxml.jackson.databind.json.JsonMapper.builder().build().readTree(descriptor.toFile());
    String adminUrl = node.get("url").asText();
    String username = node.get("username").asText();
    String password = Files.readString(Path.of(node.get("passwordFile").asText())).trim();
    // MySQL 驱动在连接阶段即要求目标库存在（Flyway create-schemas 来不及），先经管理连接
    // 建唯一 schema，@AfterAll 统一 DROP。
    try (var connection = java.sql.DriverManager.getConnection(adminUrl, username, password);
        var statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA IF NOT EXISTS `" + SCHEMA + "`");
    }
    String url =
        adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + SCHEMA + "$2");
    registry.add("spring.datasource.url", () -> url);
    registry.add("spring.datasource.username", () -> username);
    registry.add("spring.datasource.password", () -> password);
    registry.add("spring.flyway.schemas", () -> SCHEMA);
    registry.add("spring.flyway.create-schemas", () -> "true");
    registry.add("app.data-platform.export.directory", () -> "target/export-admission-mysql-d02");
  }

  @BeforeAll
  static void grantUserTriggers(@Autowired DataSource dataSource) throws Exception {
    MysqlApprovalUserFixture.grant(dataSource, SCHEMA);
    fixtureGranted = true;
  }

  @AfterAll
  static void dropSchema() throws Exception {
    var descriptor = Path.of(System.getenv("GM_PLATFORM_MYSQL"));
    var node = com.fasterxml.jackson.databind.json.JsonMapper.builder().build().readTree(descriptor.toFile());
    String adminUrl = node.get("url").asText();
    String username = node.get("username").asText();
    String password = Files.readString(Path.of(node.get("passwordFile").asText())).trim();
    try (var connection = java.sql.DriverManager.getConnection(adminUrl, username, password)) {
      MysqlApprovalUserFixture.dropSchema(connection, SCHEMA, fixtureGranted);
    }
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired DatasetJobService submissions;
  @Autowired DatasetJobRepository jobs;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetStreamFactory factory;

  String owner;
  long game, dataset, question;
  final PreviewRequest definition =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);

  @BeforeEach
  void setup() throws Exception {
    owner = registerAndLogin();
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(0);
    AdmissionRepositoryProbe.VIOLATE_CHECK_AFTER_SAVE = false;
    AdmissionRepositoryProbe.SAVE_CALLS.set(0);
    jobs.deleteAll();
    Game project = new Game();
    project.setTenantId(1L);
    project.setGameKey(UUID.randomUUID().toString());
    project.setName("AdmissionMysql");
    game = games.save(project).getId();
    dataset =
        call(
                post("/api/data-platform/datasets"),
                new DatasetForm(game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0),
                adminToken(),
                200)
            .path("id")
            .asLong();
    when(planner.prepare(eq(dataset), any()))
        .thenReturn(
            new DatasetQueryPlanner.Prepared(
                new DatasetView(
                    dataset, game, "players", "Players",
                    List.of(new Field("name", ValueType.STRING, false)), 0),
                null,
                null,
                new PreviewPlan(
                    dataset,
                    "Players",
                    "MYSQL",
                    "Default",
                    definition.context(),
                    20,
                    1000000,
                    10,
                    0,
                    "PREVIEW_ONLY",
                    new ExecutionStamp(dataset, 1, 1, 1, Map.of("dataset", 0L)),
                    List.of())));
    question =
        call(
                post("/api/data-platform/questions"),
                new QuestionContract.Form("Players", "", dataset, definition, QuestionContract.Visibility.PRIVATE, null, 0),
                adminToken(),
                200)
            .path("id")
            .asLong();
    when(factory.open(eq(dataset), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Runnable guard = invocation.getArgument(3);
              guard.run();
              return org.mockito.Mockito.mock(DatasetStream.class);
            });
  }

  /**
   * 真实 MySQL 唯一键：受理事务内漏读已提交锚（夹具）→ INSERT 真实撞
   * uq_dataset_job_request（小写约束名分类）→ 整体回滚 → 门面新事务真实重查 →
   * 同键同指纹复用原行（不建第二行、不追加审计）。
   */
  @Test
  void requestKeyUniqueConflictRollsBackAndNewTransactionReusesSameFingerprintRow() throws Exception {
    String key = UUID.randomUUID().toString();
    long anchorId;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      anchorId = submissions.submitOnce(question, new ExecutionContract.ExportRequest(0L, key, null, 0L, 0L), null).id();
    }
    AdmissionRepositoryProbe.SAVE_CALLS.set(0);
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(1);
    long reused;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      reused =
          submissions.submitOnce(question, new ExecutionContract.ExportRequest(0L, key, null, 0L, 0L), null).id();
    }
    assertThat(reused).isEqualTo(anchorId);
    assertThat(jobCount()).isEqualTo(1);
    assertThat(queuedAuditCount(anchorId)).isEqualTo(1);
    assertThat(requiredAuditCount(anchorId)).isEqualTo(1);
    assertThat(AdmissionRepositoryProbe.SAVE_CALLS.get())
        .as("仅冲突INSERT一次真实执行，重试复用不再插入")
        .isEqualTo(1);
  }

  /**
   * 真实 MySQL 唯一键 + 异事实：漏读（夹具）→ INSERT 真实撞唯一键 → 回滚 → 新事务重查
   * → 同键异指纹受控 409（ExportAdmissionConflictException），原行冻结事实不被覆盖。
   */
  @Test
  void requestKeyUniqueConflictWithDifferentFactsIsControlled409WithoutOverwrite() throws Exception {
    String key = UUID.randomUUID().toString();
    long anchorId;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      anchorId = submissions.submitOnce(question, new ExecutionContract.ExportRequest(0L, key, null, 100L, 0L), null).id();
    }
    String anchorFingerprint = (String) jobRow(anchorId).get("approval_fingerprint");
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(1);
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      assertThatThrownBy(
              () ->
                  submissions.submitOnce(
                      question, new ExecutionContract.ExportRequest(0L, key, null, 200L, 0L), null))
          .isInstanceOf(ExportAdmissionConflictException.class)
          .hasMessageContaining("请求标识已用于不同导出事实");
    }
    assertThat(jobCount()).isEqualTo(1);
    var after = jobRow(anchorId);
    assertThat((String) after.get("approval_fingerprint")).isEqualTo(anchorFingerprint);
    assertThat(((Number) after.get("allowed_max_rows")).longValue()).isEqualTo(100L);
  }

  /**
   * 真实 MySQL P-2 方言：pending-ttl-seconds=3600 时受理写入 DATE_ADD(now, INTERVAL
   * 3600 SECOND) 截止值——非 NULL、正向、接近配置，行状态一致，两审计齐备。
   */
  @Test
  void configuredPendingTtlWritesRealMysqlDeadline() throws Exception {
    long id =
        call(
                post("/api/data-platform/questions/" + question + "/exports"),
                Map.of("version", 0, "requestKey", UUID.randomUUID().toString()),
                adminToken(),
                200)
            .path("id")
            .asLong();
    var row = jobRow(id);
    Object deadline = row.get("pending_expires_at");
    assertThat(deadline).isNotNull();
    Instant expires = ((java.sql.Timestamp) deadline).toInstant();
    // DATE_ADD 走 MySQL DB 时钟：以 DB 自身 now() 为基准断言正向且接近配置，
    // 避免 JVM 时区与 DB 时区墙钟差异造成的假口径。
    Instant mysqlNow = jdbc.queryForObject("select now()", java.sql.Timestamp.class).toInstant();
    assertThat(Duration.between(mysqlNow, expires))
        .isGreaterThan(Duration.ofSeconds(3300))
        .isLessThan(Duration.ofSeconds(3900));
    assertThat((String) row.get("status")).isEqualTo("QUEUED");
    assertThat((String) row.get("approval_state")).isEqualTo("PENDING");
    assertThat(queuedAuditCount(id)).isEqualTo(1);
    assertThat(requiredAuditCount(id)).isEqualTo(1);
  }

  // ---- 断言与工具 ----

  private long jobCount() {
    return jdbc.queryForObject("select count(*) from dataset_execution_jobs", Long.class);
  }

  private long queuedAuditCount(long jobId) {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='DATASET_EXPORT_QUEUED' and target=?",
        Long.class,
        Long.toString(jobId));
  }

  private long requiredAuditCount(long jobId) {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='EXPORT_APPROVAL_REQUIRED' and target=?",
        Long.class,
        Long.toString(jobId));
  }

  private Map<String, Object> jobRow(long id) {
    return jdbc.queryForMap("select * from dataset_execution_jobs where id=?", id);
  }

  private String token;

  private String adminToken() throws Exception {
    if (token != null) return token;
    return call(
            post("/api/auth/login"),
            Map.of("username", owner, "password", "admission-test-password"),
            null,
            200)
        .path("token")
        .asText();
  }

  /** 真实用户（ADMIN，租户1）：HTTP 建题与服务层身份（授权走真实 AuthorizationService）。 */
  private String registerAndLogin() throws Exception {
    String username = "admission-mysql-" + UUID.randomUUID();
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("admission-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    token =
        call(
                post("/api/auth/login"),
                Map.of("username", username, "password", "admission-test-password"),
                null,
                200)
            .path("token")
            .asText();
    return username;
  }

  private JsonNode call(
      MockHttpServletRequestBuilder request, Object body, String bearer, int expected) throws Exception {
    if (bearer != null) request.header("Authorization", "Bearer " + bearer);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus())
        .as("HTTP status; safe response: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
