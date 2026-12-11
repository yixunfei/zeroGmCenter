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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 真实事务与真实唯一键证据（H20-ADMISSION-WIRING-TX-EVIDENCE-01，R5 §7.2/§7.4/§7.5）：
 * 真实 H2 事务管理器（JpaTransactionManager + TransactionTemplate）与真实
 * uq_dataset_job_request 唯一约束。夹具与真实数据库的边界声明见
 * {@link AdmissionRepositoryProbe}：夹具仅控制一次查锚返回（模拟 RR 旧视图漏读已提交
 * 锚，R5 §7.2）与一次写入后注入时机；INSERT、唯一键违规、回滚、新事务重查、CHECK
 * 违反均由真实数据库执行。
 *
 * <p>本测试不宣称已验证 MySQL RR 双事务交错（仅设计推演，见 R5 §7.2）；按 R5 规则
 * 保持 trigger 重叠抛错/dispatch 重叠返回，不强求所有重复请求必成功。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-admission-tx-evidence-d02;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(AdmissionRepositoryProbe.Configuration.class)
class ExportAdmissionTransactionEvidenceTest {
  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.data-platform.export.directory", () -> "target/export-admission-tx-evidence-d02");
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired DatasetScheduleService scheduler;
  @Autowired DatasetJobService submissions;
  @Autowired DatasetJobRepository jobs;
  @Autowired DatasetScheduleRepository schedules;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetStreamFactory factory;

  String owner;
  long game, dataset, question;
  final PreviewRequest definition =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);

  @BeforeEach
  void setup() throws Exception {
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(0);
    AdmissionRepositoryProbe.VIOLATE_CHECK_AFTER_SAVE = false;
    AdmissionRepositoryProbe.SAVE_CALLS.set(0);
    jobs.deleteAll();
    schedules.deleteAll();
    jdbc.update("delete from audit_logs");
    owner = registerAndLogin();
    Game project = new Game();
    project.setTenantId(1L);
    project.setGameKey(UUID.randomUUID().toString());
    project.setName("AdmissionTxEvidence");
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
   * 手动入口最外层：受理事务内漏读已提交锚（夹具一次）→ INSERT 真实撞
   * uq_dataset_job_request（H2 大写约束名）→ 整体回滚 → 门面新事务真实重查 → 同键同
   * 指纹复用原行（真实 INSERT 仅一次，无新行、无新审计）。
   */
  @Test
  void requestKeyUniqueConflictRollsBackAndNewTransactionReusesSameFingerprintRow() throws Exception {
    String key = key();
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
    assertThat(jobCount()).as("新事务重查后复用原行，不建第二行").isEqualTo(1);
    assertThat(queuedAuditCount(anchorId)).isEqualTo(1);
    assertThat(requiredAuditCount(anchorId)).isEqualTo(1);
    assertThat(AdmissionRepositoryProbe.SAVE_CALLS.get())
        .as("仅冲突INSERT一次真实执行，重试复用不再插入")
        .isEqualTo(1);
  }

  /**
   * 手动入口最外层：漏读已提交锚（夹具一次）→ INSERT 真实撞唯一键 → 回滚 → 新事务重查
   * → 同键异指纹受控 409（{@link ExportAdmissionConflictException}），原行冻结事实不
   * 被覆盖、无新审计。
   */
  @Test
  void requestKeyUniqueConflictWithDifferentFactsIsControlled409WithoutOverwrite() throws Exception {
    String key = key();
    long anchorId;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      anchorId = submissions.submitOnce(question, new ExecutionContract.ExportRequest(0L, key, null, 100L, 0L), null).id();
    }
    String anchorFingerprint = (String) jobRow(anchorId).get("APPROVAL_FINGERPRINT");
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
    assertThat((String) after.get("APPROVAL_FINGERPRINT")).isEqualTo(anchorFingerprint);
    assertThat(((Number) after.get("ALLOWED_MAX_ROWS")).longValue()).isEqualTo(100L);
    assertThat(queuedAuditCount(anchorId)).isEqualTo(1);
    assertThat(requiredAuditCount(anchorId)).isEqualTo(1);
  }

  /**
   * 无锚最多一次重试：夹具使两轮查锚均漏读（旧视图持续过期），两次 INSERT 均真实撞
   * 唯一键，第二次冲突按可重试错误原样传播；原锚行与其审计保持不变。
   */
  @Test
  void requestKeyUniqueConflictWithoutAnchorRetriesAtMostOnce() throws Exception {
    String key = key();
    long anchorId;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      anchorId = submissions.submitOnce(question, new ExecutionContract.ExportRequest(0L, key, null, 0L, 0L), null).id();
    }
    AdmissionRepositoryProbe.SAVE_CALLS.set(0);
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(2); // 两轮受理（初受理+唯一一次重试）查锚均漏读
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      assertThatThrownBy(
              () ->
                  submissions.submitOnce(
                      question, new ExecutionContract.ExportRequest(0L, key, null, 0L, 0L), null))
          .isInstanceOf(DataIntegrityViolationException.class);
    }
    assertThat(AdmissionRepositoryProbe.SAVE_CALLS.get())
        .as("初受理一次+唯一一次重试各真实INSERT一次，共两次")
        .isEqualTo(2);
    assertThat(jobCount()).isEqualTo(1);
    assertThat(jobs.findById(anchorId).orElseThrow().getApprovalFingerprint()).isNotNull();
    assertThat(queuedAuditCount(anchorId)).isEqualTo(1);
    assertThat(requiredAuditCount(anchorId)).isEqualTo(1);
  }

  /**
   * 其他真实完整性异常传播不重试：夹具仅控制时机——真实 saveAndFlush 落行后，同一事务
   * 内执行真实 UPDATE 将 approval_state 写为非法值，触发真实
   * chk_dataset_job_approval_state CHECK 违反。该异常不匹配唯一键分类 → 门面原样传播、
   * 不重试，事务整体回滚（无行、无审计）。
   */
  @Test
  void otherRealIntegrityViolationPropagatesWithoutRetry() throws Exception {
    AdmissionRepositoryProbe.VIOLATE_CHECK_AFTER_SAVE = true;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      assertThatThrownBy(
              () ->
                  submissions.submitOnce(
                      question, new ExecutionContract.ExportRequest(0L, key(), null, 0L, 0L), null))
          .isInstanceOf(DataIntegrityViolationException.class);
    }
    assertThat(AdmissionRepositoryProbe.SAVE_CALLS.get())
        .as("非唯一键完整性异常不重试，仅一次真实INSERT（随事务回滚）")
        .isEqualTo(1);
    assertThat(jobCount()).as("非唯一键完整性异常同样整体回滚").isZero();
    assertThat(queuedAuditCount()).isZero();
  }

  /**
   * trigger 最外层：计划锁事务内漏读已提交锚（夹具一次）→ INSERT 真实撞唯一键 → 计划
   * 锁/建行/审计整体回滚 → 门面新事务重做计划行锁、版本与重叠校验并真实重查 → 同键同
   * 指纹复用原行（不暂停计划、不追加审计）。
   */
  @Test
  void triggerOnceUniqueConflictRollsBackAndReusesInNewTransaction() throws Exception {
    long scheduleId = schedule();
    var plan = schedules.findById(scheduleId).orElseThrow();
    String key = key();
    long anchorId;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      anchorId =
          scheduler
              .triggerOnce(scheduleId, plan.getVersion(), new ExecutionContract.ExportRequest(0L, key, null, 0L, 0L))
              .id();
    }
    var anchor = jobs.findById(anchorId).orElseThrow();
    anchor.setStatus("CANCELLED");
    jobs.saveAndFlush(anchor);
    AdmissionRepositoryProbe.SAVE_CALLS.set(0);
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(1);
    long reused;
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      reused =
          scheduler
              .triggerOnce(scheduleId, plan.getVersion(), new ExecutionContract.ExportRequest(0L, key, null, 0L, 0L))
              .id();
    }
    assertThat(reused).isEqualTo(anchorId);
    assertThat(jobCount()).isEqualTo(1);
    assertThat(queuedAuditCount(anchorId)).isEqualTo(1);
    assertThat(requiredAuditCount(anchorId)).isEqualTo(1);
    assertThat(schedules.findById(scheduleId).orElseThrow().isEnabled()).isTrue();
    assertThat(AdmissionRepositoryProbe.SAVE_CALLS.get())
        .as("仅冲突INSERT一次真实执行，重试复用不再插入")
        .isEqualTo(1);
  }

  /**
   * dispatch 最外层（R5 §7.4/§7.5）：计划锁事务内漏读已提交的手动锚行（夹具一次）→
   * INSERT 真实撞唯一键 → 异常不属于领域拒绝，传播使 dispatch 整体回滚：
   * nextRunAt/updatedAt/lastRunAt/enabled/failure 全部不变、无 BLOCKED 审计、无新行。
   * 下一轮固定 due 重新走 enabled/due/重叠门禁后真实查到锚 → 异指纹受控冲突 → 暂停 +
   * BLOCKED（R5 §7.5：下一tick分类为冲突并暂停，绝非必定复用成功）。
   */
  @Test
  void dispatchUniqueConflictRollsBackScheduleFieldsAndNextRoundReentersGates() throws Exception {
    long scheduleId = schedule();
    var before = schedules.findById(scheduleId).orElseThrow();
    Instant due = Instant.now().minusSeconds(3600);
    before.setNextRunAt(due);
    schedules.saveAndFlush(before);
    var snapshot = schedules.findById(scheduleId).orElseThrow();
    Instant nextRunAt = snapshot.getNextRunAt();
    Instant updatedAt = snapshot.getUpdatedAt();
    Instant lastRunAt = snapshot.getLastRunAt();
    String dispatchKey = "schedule-" + scheduleId + "-" + due.toEpochMilli();
    try (var context = new BackgroundExecutionContext(1L, game, null, owner)) {
      long manual = submissions.submitOnce(question, new ExecutionContract.ExportRequest(0L, dispatchKey, null, 0L, 0L), null).id();
      assertThat(jobs.findById(manual).orElseThrow().getScheduleId()).isNull();
    }
    AdmissionRepositoryProbe.MISS_ANCHOR_LOOKUPS.set(1);
    boolean propagated = false;
    try {
      scheduler.dispatch(scheduleId);
    } catch (DataIntegrityViolationException expected) {
      propagated = true;
    }
    assertThat(propagated).as("唯一键冲突必须传播出dispatch整体回滚，不得吞掉").isTrue();
    assertThat(jobCount()).as("仅剩原手动行，dispatch未建行").isEqualTo(1);
    assertThat(queuedAuditCount()).isEqualTo(1);
    assertThat(requiredAuditCount()).isEqualTo(1);
    assertThat(blockedAuditCount()).as("唯一键冲突不是领域拒绝，不BLOCKED").isZero();
    var afterRollback = schedules.findById(scheduleId).orElseThrow();
    assertThat(afterRollback.getNextRunAt()).isEqualTo(nextRunAt);
    assertThat(afterRollback.getUpdatedAt()).isEqualTo(updatedAt);
    assertThat(afterRollback.getLastRunAt()).isEqualTo(lastRunAt);
    assertThat(afterRollback.isEnabled()).isTrue();
    assertThat(afterRollback.getFailure()).isNull();

    // 下一轮：固定 due 未推进（回滚），enabled/due/重叠门禁重新判定后真实查锚 →
    // 异指纹受控冲突 → 暂停 + BLOCKED。
    scheduler.dispatch(scheduleId);
    assertThat(jobCount()).isEqualTo(1);
    var paused = schedules.findById(scheduleId).orElseThrow();
    assertThat(paused.isEnabled()).isFalse();
    assertThat(paused.getFailure()).contains("重新校验");
    assertThat(blockedAuditCount()).isEqualTo(1);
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

  private long blockedAuditCount() {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action='DATASET_SCHEDULE_BLOCKED'", Long.class);
  }

  private Map<String, Object> jobRow(long id) {
    return jdbc.queryForMap("select * from dataset_execution_jobs where id=?", id);
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }

  private long schedule() throws Exception {
    return call(
            post("/api/data-platform/schedules"),
            new ExecutionContract.ScheduleForm("Daily", question, 0, 1440, true, Instant.now().plusSeconds(60), 0),
            adminToken(),
            200)
        .path("id")
        .asLong();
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

  /** 真实用户（ADMIN，租户1）用于 HTTP 建题与服务层身份（授权走真实 AuthorizationService）。 */
  private String registerAndLogin() throws Exception {
    String username = "admission-tx-" + UUID.randomUUID();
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
