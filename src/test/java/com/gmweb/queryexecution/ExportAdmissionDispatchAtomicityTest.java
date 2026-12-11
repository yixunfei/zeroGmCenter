package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * dispatch 受理原子边界正式测试（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01，自 V01
 * 反例提升）。断言的边界：建行/审计写入阶段的异常（如 REQUIRED 审计失败）不是领域拒绝，
 * 必须传播出 dispatch 事务，使计划/租户/任务/审计整体回滚（无任务行、无两审计、计划
 * nextRunAt/updatedAt/lastRunAt/enabled/failure 全部不变、无 BLOCKED 审计）；只有建行前
 * 的明确领域拒绝（本类用同键异指纹受控冲突实证）才暂停 + BLOCKED。受理为 REQUIRED
 * 同事务审计，不使用 REQUIRES_NEW 独立提交。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-admission-atomicity-d02;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ExportAdmissionDispatchAtomicityTest {
  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.data-platform.export.directory", () -> "target/export-admission-atomicity-d02");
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
    project.setName("AdmissionAtomicity");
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
              return org.mockito.Mockito.mock(DatasetStream.class);
            });
  }

  /**
   * V01 红灯反例正式提升（V01 probe dispatchAuditFailureMustRollbackWholeAdmission）：
   * 任务已 INSERT + QUEUED 审计成功后，REQUIRED 审计抛 IllegalStateException。旧实现
   * dispatch 宽泛捕获 IllegalStateException 当领域拒绝吞掉（计划不回滚、任务实际提交=1）；
   * 修复后该异常必须传播出 dispatch，计划/租户/任务/审计整体回滚。
   */
  @Test
  void dispatchAuditFailureMustRollbackWholeAdmission() throws Exception {
    long scheduleId = schedule();
    var before = schedules.findById(scheduleId).orElseThrow();
    before.setNextRunAt(Instant.now().minusSeconds(3600));
    schedules.saveAndFlush(before);
    var snapshot = schedules.findById(scheduleId).orElseThrow();
    Instant nextRunAt = snapshot.getNextRunAt();
    Instant updatedAt = snapshot.getUpdatedAt();
    Instant lastRunAt = snapshot.getLastRunAt();
    doThrow(new IllegalStateException("REQUIRED 审计写入失败"))
        .when(audit)
        .record(any(), eq("EXPORT_APPROVAL_REQUIRED"), any(), any());
    boolean propagated = false;
    try {
      scheduler.dispatch(scheduleId);
    } catch (RuntimeException expected) {
      propagated = true;
    }
    assertThat(propagated).as("写入/审计异常必须传播出dispatch，不得被当作领域拒绝吞掉").isTrue();
    assertThat(jobCount()).as("任务不得提交（H01实测旧行为为1，必须为0）").isZero();
    assertThat(queuedAuditCount()).isZero();
    assertThat(requiredAuditCount()).isZero();
    assertThat(blockedAuditCount()).as("写入异常不是领域拒绝，不得暂停/BLOCKED").isZero();
    var after = schedules.findById(scheduleId).orElseThrow();
    assertThat(after.getNextRunAt()).isEqualTo(nextRunAt);
    assertThat(after.getUpdatedAt()).isEqualTo(updatedAt);
    assertThat(after.getLastRunAt()).isEqualTo(lastRunAt);
    assertThat(after.isEnabled()).isTrue();
    assertThat(after.getFailure()).isNull();
  }

  /** 正例：成功 dispatch 建行、推进 lastRunAt/nextRunAt、不暂停。 */
  @Test
  void dispatchAdmissionSuccessCreatesJobAndAdvancesSchedule() throws Exception {
    long scheduleId = schedule();
    var before = schedules.findById(scheduleId).orElseThrow();
    before.setNextRunAt(Instant.now().minusSeconds(3600));
    schedules.saveAndFlush(before);
    scheduler.dispatch(scheduleId);
    assertThat(jobCount()).isEqualTo(1);
    var row = jobs.findAll().get(0);
    assertThat(row.getStatus()).isEqualTo("QUEUED");
    assertThat(row.getApprovalState()).isEqualTo(com.gmweb.queryexecution.approval.ApprovalState.PENDING);
    assertThat(queuedAuditCount(row.getId())).isEqualTo(1);
    assertThat(requiredAuditCount(row.getId())).isEqualTo(1);
    var after = schedules.findById(scheduleId).orElseThrow();
    assertThat(after.getLastRunAt()).isNotNull();
    assertThat(after.getNextRunAt()).isAfter(Instant.now());
    assertThat(after.isEnabled()).isTrue();
    assertThat(after.getFailure()).isNull();
    assertThat(blockedAuditCount()).isZero();
  }

  /**
   * 正例：建行前真实领域拒绝（dispatch 键被手动行占用，计划身份进指纹 → 异指纹受控
   * 冲突）→ dispatch 捕获明确领域类型，暂停 + BLOCKED 审计；原行不被覆盖、无第二行。
   */
  @Test
  void dispatchDomainRejectionBeforeRowCreationPausesScheduleWithBlockedAudit() throws Exception {
    long scheduleId = schedule();
    var plan = schedules.findById(scheduleId).orElseThrow();
    Instant due = Instant.now().minusSeconds(3600);
    plan.setNextRunAt(due);
    schedules.saveAndFlush(plan);
    String dispatchKey = "schedule-" + scheduleId + "-" + due.toEpochMilli();
    long manual = submit(Map.of("version", 0, "requestKey", dispatchKey));
    String manualFingerprint =
        (String) jobRow(manual).get("APPROVAL_FINGERPRINT");
    scheduler.dispatch(scheduleId);
    assertThat(jobCount()).as("领域拒绝不建第二行").isEqualTo(1);
    assertThat((String) jobRow(manual).get("APPROVAL_FINGERPRINT"))
        .isEqualTo(manualFingerprint);
    var after = schedules.findById(scheduleId).orElseThrow();
    assertThat(after.isEnabled()).as("建行前领域拒绝暂停计划").isFalse();
    assertThat(after.getFailure()).contains("重新校验");
    assertThat(after.getLastRunAt()).as("领域拒绝未成功受理，lastRunAt 不推进").isNull();
    assertThat(after.getNextRunAt())
        .as("暂停路径下 nextRunAt 仍按 bounded misfire 推进到未来（既有行为，enabled=false 不会再跑）")
        .isAfter(Instant.now());
    assertThat(blockedAuditCount()).isEqualTo(1);
    assertThat(queuedAuditCount(manual)).isEqualTo(1);
    assertThat(requiredAuditCount(manual)).isEqualTo(1);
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
    String username = "admission-atomicity-" + UUID.randomUUID();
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
