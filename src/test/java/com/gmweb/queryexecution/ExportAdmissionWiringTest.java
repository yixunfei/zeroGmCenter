package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.service.AuditService;
import com.gmweb.questions.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * H20-EXPORT-APPROVAL-ADMISSION-WIRING / R1 定向集成反例/正例（H2 事务）。
 *
 * <p>覆盖验收反例与正例：
 * <ol>
 *   <li>REJECT（不支持格式 JSON、请求超硬天花板）在任何 INSERT/文件/QUEUED 审计前返回，
 *       任务行数与审计行数均可证明为 0；</li>
 *   <li>REQUIRED（默认保守配置：阈值未配置）建行冻结完整事实（指纹/规则版本/预算/format）
 *       且 QUEUED + EXPORT_APPROVAL_REQUIRED 审计与行内事实一致；P-2 未配置 →
 *       pending_expires_at 为 NULL（安全关闭，不伪造批准有效期）；</li>
 *   <li>同租户同 requestKey 同事实三入口复用（手动重复提交、计划同日重派发均不建第二行、
 *       不重复审计）；异事实/计划身份同键 → 受控 409，不覆盖原行、不暂停计划；</li>
 *   <li>审计写入失败 → 受理事务整体回滚（无任务行、无 QUEUED 审计），不误归为幂等成功。</li>
 * </ol>
 * NOT_REQUIRED 经三入口在本切片不可达（已接受估计语义：完整导出为全量读取 → 字节恒
 * UNKNOWN → SIZE_UNKNOWN → REQUIRED），见交付说明；此处不伪造。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-admission-wiring;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ExportAdmissionWiringTest {
  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.data-platform.export.directory", () -> "target/export-admission-wiring");
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired DatasetScheduleService scheduler;
  @Autowired DatasetJobRepository jobs;
  @Autowired DatasetScheduleRepository schedules;
  @Autowired DatasetQuestionRepository questions;
  @SpyBean AuditService audit;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetStreamFactory factory;

  String admin;
  long game, dataset, question;
  final PreviewRequest definition =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);

  @BeforeEach
  void setup() throws Exception {
    jobs.deleteAll();
    schedules.deleteAll();
    jdbc.update("delete from audit_logs");
    admin = login();
    Game project = new Game();
    project.setTenantId(1L);
    project.setGameKey(UUID.randomUUID().toString());
    project.setName("Admission");
    game = games.save(project).getId();
    dataset =
        call(
                post("/api/data-platform/datasets"),
                new DatasetForm(game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0),
                admin,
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
                admin,
                200)
            .path("id")
            .asLong();
    when(factory.open(eq(dataset), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Runnable guard = invocation.getArgument(3);
              guard.run();
              return mock(DatasetStream.class);
            });
  }

  @Test
  void rejectUnsupportedFormatHappensBeforeAnyInsertOrAudit() throws Exception {
    // JSON-WRITER R1 后 JSON 可执行；未知非空格式仍是受理前拒绝的 fail-closed 样本。
    call(
        post("/api/data-platform/questions/" + question + "/exports"),
        Map.of("version", 0, "requestKey", key(), "format", "LEGACY_FORMAT"),
        admin,
        400);
    assertThat(jobCount()).isZero();
    assertThat(queuedAuditCount()).isZero();
    assertThat(requiredAuditCount()).isZero();
  }

  @Test
  void rejectCeilingExceedingRequestHappensBeforeAnyInsertOrAudit() throws Exception {
    // 执行上限（=未配置可审批天花板时的保守硬上界）为 500 行；显式请求 600 行必须拒绝。
    call(
        post("/api/data-platform/questions/" + question + "/exports"),
        Map.of("version", 0, "requestKey", key(), "requestedMaxRows", 600),
        admin,
        400);
    assertThat(jobCount()).isZero();
    assertThat(queuedAuditCount()).isZero();
    assertThat(requiredAuditCount()).isZero();
  }

  @Test
  void requiredAdmissionFreezesFactsAndWritesBothAuditsAtomically() throws Exception {
    JsonNode submitted = call(
        post("/api/data-platform/questions/" + question + "/exports"),
        Map.of("version", 0, "requestKey", key()), admin, 200);
    long id = submitted.path("id").asLong();
    assertThat(submitted.path("approvalState").asText()).isEqualTo("PENDING");
    assertThat(submitted.has("approvalFingerprint")).isFalse();
    JsonNode listed = call(get("/api/data-platform/jobs").param("gameId", Long.toString(game)), null, admin, 200)
        .path("items").get(0);
    assertThat(listed.path("id").asLong()).isEqualTo(id);
    assertThat(listed.path("status").asText()).isEqualTo("QUEUED");
    assertThat(listed.path("approvalState").asText()).isEqualTo("PENDING");
    assertThat(listed.path("format").asText()).isEqualTo("CSV");
    assertThat(listed.has("approvalFingerprint")).isFalse();
    var row = jobRow(id);
    assertThat(text(row, "STATUS")).isEqualTo("QUEUED");
    assertThat(text(row, "APPROVAL_STATE")).isEqualTo("PENDING");
    assertThat(text(row, "APPROVAL_FINGERPRINT")).hasSize(64).matches("[0-9a-f]{64}");
    assertThat(text(row, "APPROVAL_RULES_VERSION")).isEqualTo("policy-test-v1");
    assertThat(num(row, "ALLOWED_MAX_ROWS")).isEqualTo(500L);
    assertThat(num(row, "ALLOWED_MAX_BYTES")).isEqualTo(4096L);
    assertThat(text(row, "FORMAT")).isEqualTo("CSV");
    // P-2 未配置：不写待决期限（安全关闭），绝不伪造批准有效期。
    assertThat(row.get("PENDING_EXPIRES_AT")).isNull();
    assertThat(queuedAuditCount(id)).isEqualTo(1);
    assertThat(requiredAuditCount(id)).isEqualTo(1);
    String detail = requiredAuditDetail(id);
    assertThat(detail)
        .contains("fp=" + text(row, "APPROVAL_FINGERPRINT").substring(0, 12))
        .contains("rules=policy-test-v1")
        .contains("THRESHOLD_UNCONFIGURED")
        .contains("estimate=UNKNOWN");
  }

  @Test
  void jsonAdmissionReturnsThePersistedFormat() throws Exception {
    JsonNode submitted = call(
        post("/api/data-platform/questions/" + question + "/exports"),
        Map.of("version", 0, "requestKey", key(), "format", "JSON"), admin, 200);
    assertThat(submitted.path("format").asText()).isEqualTo("JSON");
    assertThat(text(jobRow(submitted.path("id").asLong()), "FORMAT")).isEqualTo("JSON");
  }

  @Test
  void sameKeySameFactsAreReusedWithoutSecondRowOrAudit() throws Exception {
    String requestKey = key();
    long first = submit(Map.of("version", 0, "requestKey", requestKey));
    long second = submit(Map.of("version", 0, "requestKey", requestKey));
    assertThat(second).isEqualTo(first);
    assertThat(jobCount()).isEqualTo(1);
    assertThat(queuedAuditCount(first)).isEqualTo(1);
    assertThat(requiredAuditCount(first)).isEqualTo(1);
  }

  @Test
  void sameKeyDifferentFactsIsControlled409AndKeepsOriginalRow() throws Exception {
    String requestKey = key();
    long id = submit(Map.of("version", 0, "requestKey", requestKey, "requestedMaxRows", 100));
    var original = jobRow(id);
    call(
        post("/api/data-platform/questions/" + question + "/exports"),
        Map.of("version", 0, "requestKey", requestKey, "requestedMaxRows", 200),
        admin,
        409);
    var after = jobRow(id);
    assertThat(jobCount()).isEqualTo(1);
    assertThat(after.get("APPROVAL_FINGERPRINT")).isEqualTo(original.get("APPROVAL_FINGERPRINT"));
    assertThat(num(after, "ALLOWED_MAX_ROWS")).isEqualTo(100L);
  }

  @Test
  void scheduleIdentitySameKeyIsControlled409AndKeepsPlanEnabled() throws Exception {
    // 手动行与计划行使用同一 requestKey：计划身份进入指纹（F-2/F-16）→ 异指纹 → 409，
    // 不新建第二行、不覆盖手动行、不暂停计划。
    String requestKey = key();
    long manual = submit(Map.of("version", 0, "requestKey", requestKey));
    long scheduleId = schedule();
    var plan = schedules.findById(scheduleId).orElseThrow();
    call(
        post("/api/data-platform/schedules/" + scheduleId + "/trigger"),
        Map.of("version", plan.getVersion(), "requestKey", requestKey),
        admin,
        409);
    assertThat(jobCount()).isEqualTo(1);
    assertThat(jobRow(manual).get("APPROVAL_FINGERPRINT")).isNotNull();
    assertThat(schedules.findById(scheduleId).orElseThrow().isEnabled()).isTrue();
  }

  @Test
  void dispatchEntryFreezesSameFactsAndReusesSameDayKey() throws Exception {
    long scheduleId = schedule();
    Instant firstDue = Instant.now().minusSeconds(3600);
    var plan0 = schedules.findById(scheduleId).orElseThrow();
    plan0.setNextRunAt(firstDue);
    schedules.saveAndFlush(plan0);
    // 直接调用计划受理事务（与 DatasetScheduleService.dispatchTick 同一路径）。
    ReflectionTestUtils.invokeMethod(scheduler, "dispatch", scheduleId);
    assertThat(jobCount()).isEqualTo(1);
    var row = jobRow(jobs.findAll().get(0).getId());
    assertThat(text(row, "APPROVAL_STATE")).isEqualTo("PENDING");
    assertThat(text(row, "APPROVAL_RULES_VERSION")).isEqualTo("policy-test-v1");
    assertThat(text(row, "APPROVAL_FINGERPRINT")).hasSize(64);
    assertThat(num(row, "ALLOWED_MAX_ROWS")).isEqualTo(500L);
    assertThat(queuedAuditCount(jobs.findAll().get(0).getId())).isEqualTo(1);
    assertThat(requiredAuditCount(jobs.findAll().get(0).getId())).isEqualTo(1);

    // 同一到期点重复派发（requestKey=schedule-{id}-{due} 相同；旧任务已不在 QUEUED/RUNNING）：
    // 同键同事实 → 受理复用锚行，不建第二行、不重复 QUEUED/REQUIRED 审计、原指纹不变。
    var prior = jobs.findAll().get(0);
    prior.setStatus("CANCELLED");
    jobs.saveAndFlush(prior);
    String anchorFingerprint = prior.getApprovalFingerprint();
    var again = schedules.findById(scheduleId).orElseThrow();
    again.setNextRunAt(firstDue);
    schedules.saveAndFlush(again);
    ReflectionTestUtils.invokeMethod(scheduler, "dispatch", scheduleId);
    assertThat(jobCount()).isEqualTo(1);
    var reused = jobs.findAll().get(0);
    assertThat(reused.getApprovalFingerprint()).isEqualTo(anchorFingerprint);
    assertThat(queuedAuditCount(reused.getId())).isEqualTo(1);
    assertThat(requiredAuditCount(reused.getId())).isEqualTo(1);
    // 受理失败已不是这里的行为：计划不暂停（复用成功路径）。
    assertThat(schedules.findById(scheduleId).orElseThrow().isEnabled()).isTrue();
  }

  @Test
  void auditFailureInsideAdmissionRollsBackRowAndQueuedAudit() throws Exception {
    doThrow(new IllegalStateException("审计写入失败"))
        .when(audit)
        .record(any(), eq("EXPORT_APPROVAL_REQUIRED"), any(), any());
    call(post("/api/data-platform/questions/" + question + "/exports"), Map.of("version", 0, "requestKey", key()), admin, 409);
    // 建行、QUEUED 审计与 REQUIRED 审计同事务：任一失败整体回滚，不误归为幂等成功。
    assertThat(jobCount()).isZero();
    assertThat(queuedAuditCount()).isZero();
  }

  // ---- 断言与工具 ----

  private long jobCount() {
    return jdbc.queryForObject("select count(*) from dataset_execution_jobs", Long.class);
  }

  private long queuedAuditCount() {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='DATASET_EXPORT_QUEUED'", Long.class);
  }

  private long queuedAuditCount(long jobId) {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='DATASET_EXPORT_QUEUED' and target=?",
        Long.class,
        Long.toString(jobId));
  }

  private long requiredAuditCount() {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='EXPORT_APPROVAL_REQUIRED'", Long.class);
  }

  private long requiredAuditCount(long jobId) {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='EXPORT_APPROVAL_REQUIRED' and target=?",
        Long.class,
        Long.toString(jobId));
  }

  private String requiredAuditDetail(long jobId) {
    return jdbc.queryForObject(
        "select detail from audit_logs where action='EXPORT_APPROVAL_REQUIRED' and target=?",
        String.class,
        Long.toString(jobId));
  }

  private Map<String, Object> jobRow(long id) {
    return jdbc.queryForMap("select * from dataset_execution_jobs where id=?", id);
  }

  private static String text(Map<String, Object> row, String column) {
    return (String) row.get(column);
  }

  private static Long num(Map<String, Object> row, String column) {
    Object value = row.get(column);
    return value == null ? null : ((Number) value).longValue();
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }

  private long schedule() throws Exception {
    return call(
            post("/api/data-platform/schedules"),
            new ExecutionContract.ScheduleForm("Daily", question, 0, 1440, true, Instant.now().plusSeconds(60), 0),
            admin,
            200)
        .path("id")
        .asLong();
  }

  private long submit(Map<String, Object> body) throws Exception {
    return call(post("/api/data-platform/questions/" + question + "/exports"), body, admin, 200)
        .path("id")
        .asLong();
  }

  private String login() throws Exception {
    String username = "admission-" + UUID.randomUUID();
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("admission-test-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    return call(
            post("/api/auth/login"),
            Map.of("username", username, "password", "admission-test-password"),
            null,
            200)
        .path("token")
        .asText();
  }

  private JsonNode call(
      MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus())
        .as("HTTP status; safe response: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
