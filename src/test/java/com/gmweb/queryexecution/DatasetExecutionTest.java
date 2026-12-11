package com.gmweb.queryexecution;

import com.fasterxml.jackson.databind.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.questions.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:dataset-execution;MODE=MySQL;DB_CLOSE_DELAY=-1", "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false", "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600", "app.data-platform.export.max-bytes=4096",
    "app.platform.query.approval-approved-ttl-seconds=3600"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DatasetExecutionTest {
  static final Path directory = Path.of("target", "execution-test-" + UUID.randomUUID()).toAbsolutePath();
  @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) { registry.add("app.data-platform.export.directory", directory::toString); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users; @Autowired GameRepository games; @Autowired PasswordEncoder encoder;
  @Autowired DatasetJobRepository jobs; @Autowired DatasetJobStore store; @Autowired DatasetJobRunner runner;
  @Autowired DatasetScheduleRepository schedules; @Autowired DatasetScheduleService scheduler;
  @Autowired DatasetQuestionRepository questions; @Autowired FieldPolicyRepository policies;
  @Autowired com.gmweb.service.DailyExportQuota dailyQuota;
  @Autowired com.gmweb.service.ExportQuotaService presetQuota;
  @Autowired ExportApprovalDecisionService decisions;
  @MockBean DatasetQueryPlanner planner; @MockBean DatasetStreamFactory factory;
  String admin, other, approver; long game, dataset, question;
  final PreviewRequest definition = new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);
  @BeforeEach void setup() throws Exception {
    jobs.deleteAll(); schedules.deleteAll(); jdbc.update("delete from dataset_export_usage");
    // QG-0：日额度真源改为设置单行；本套件仍以 600 作为平台默认上限。
    jdbc.update("update platform_export_settings set daily_default_rows=600 where id=1");
    admin = login("ADMIN"); other = login("ADMIN");
    approver = registerUser("ADMIN");
    Game project = new Game(); project.setTenantId(1L); project.setGameKey(UUID.randomUUID().toString()); project.setName("Execution"); game = games.save(project).getId();
    dataset = call(post("/api/data-platform/datasets"), new DatasetForm(game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0), admin, 200).path("id").asLong();
    // H20 受理装配要求 Prepared.dataset() 提供字段元数据（真实 planner 不变式）；id 取真实 dataset。
    when(planner.prepare(eq(dataset), any())).thenReturn(new DatasetQueryPlanner.Prepared(
        new DatasetView(dataset, game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0), null, null,
        new PreviewPlan(dataset, "Players", "MYSQL", "Default", definition.context(), 20, 1000000, 10, 0, "PREVIEW_ONLY",
            new ExecutionStamp(dataset, 1, 1, 1, Map.of("dataset", 0L)), List.of())));
    question = call(post("/api/data-platform/questions"), new QuestionContract.Form("Players", "", dataset, definition, QuestionContract.Visibility.PRIVATE, null, 0), admin, 200).path("id").asLong();
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> {
      Runnable guard = invocation.getArgument(3); guard.run(); var stream = mock(DatasetStream.class);
      when(stream.confirmedComplete()).thenReturn(true); // complete native read, like the real stream
      when(stream.next(anyInt(), anyLong())).thenAnswer(read -> { guard.run(); return new DatasetStream.Batch(List.of(new Field("name", ValueType.STRING, true)),
          List.of(Map.of("name", "=SUM(1,2)"), Map.of("name", "Ada\nquoted \"value\"")), false, "test native stream"); });
      return stream;
    });
  }
  @Test void exportIsIdempotentFullProtectedAndDownloadedWithCurrentPolicy() throws Exception {
    String key = UUID.randomUUID().toString(); long id = submit(key);
    // H20-READ-API：非 owner 的 export:approve 审批人可读详情元数据；无 assignment 时值不可见，
    // 但审批读权限不放开下载（download 仍由 jobs.owned 拒绝非 owner）。
    var detail = call(get("/api/data-platform/jobs/" + id), null, other, 200);
    assertThat(detail.path("approval").path("valuesVisible").asBoolean()).isFalse();
    call(get("/api/data-platform/jobs/" + id + "/content"), null, other, 403);
    assertThat(submit(key)).isEqualTo(id);
    runner.run(id); DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED"); assertThat(job.getRowCount()).isEqualTo(2);
    assertThat(Files.readString(directory.resolve(job.getArtifactKey()))).contains("'" + "=SUM(1,2)").contains("Ada\nquoted \"\"value\"\"");
    var pending = mvc.perform(get("/api/data-platform/jobs/" + id + "/content").header("Authorization", "Bearer " + admin)).andReturn();
    pending.getAsyncResult(10000); var downloaded = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
    assertThat(downloaded.getStatus()).isEqualTo(200); assertThat(downloaded.getContentAsByteArray()).hasSize((int) job.getByteCount());
    FieldPolicy policy = new FieldPolicy(); policy.setTenantId(1L); policy.setResourceKind("dataset:" + dataset); policy.setFieldName("name"); policy.setMasked(true); policies.saveAndFlush(policy);
    call(get("/api/data-platform/jobs/" + id + "/content"), null, admin, 409);
  }

  @Test void concurrentCursorNextMarksOnlyTheInFlightConflictRetryable() throws Exception {
    var stream = mock(DatasetStream.class);
    when(factory.open(eq(dataset), any(), any(), any())).thenReturn(stream);
    var first = new DatasetStream.Batch(List.of(), List.of(Map.of("name", "first")), true, "snapshot");
    var second = new DatasetStream.Batch(List.of(), List.of(Map.of("name", "second")), false, "snapshot");
    var reading = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(stream.next(20, 100_000)).thenReturn(first).thenAnswer(call -> {
      reading.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return second;
    });
    var opened = call(post("/api/data-platform/read/" + dataset + "/sessions"), definition, admin, 200);
    String session = "/api/data-platform/sessions/" + opened.path("cursor").asText();
    var request = new QuerySessionController.Next(1);
    var executor = Executors.newSingleThreadExecutor();
    try {
      var pending = executor.submit(() -> call(post(session + "/next"), request, admin, 200));
      assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
      var busy = mvc.perform(post(session + "/next").header("Authorization", "Bearer " + admin)
              .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(request)))
          .andReturn().getResponse();
      assertThat(busy.getStatus()).isEqualTo(409);
      var refusal = json.readTree(busy.getContentAsString()).path("error");
      assertThat(refusal.path("code").asText()).isEqualTo("QUERY_CURSOR_BUSY");
      assertThat(refusal.path("retryable").asBoolean()).isTrue();
      verify(stream, never()).close();
      release.countDown();

      var delivered = pending.get(10, TimeUnit.SECONDS);
      assertThat(delivered.path("batch").path("rows").get(0).path("name").asText()).isEqualTo("second");
      assertThat(call(post(session + "/next"), request, admin, 200)).isEqualTo(delivered);
      verify(stream, times(2)).next(20, 100_000);
    } finally {
      release.countDown();
      executor.shutdown();
      if (!executor.awaitTermination(10, TimeUnit.SECONDS)) executor.shutdownNow();
      call(delete(session), null, admin, 200);
    }
    var closed = mvc.perform(post(session + "/next").header("Authorization", "Bearer " + admin)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(request)))
        .andReturn().getResponse();
    assertThat(closed.getStatus()).isEqualTo(409);
    var refusal = json.readTree(closed.getContentAsString()).path("error");
    assertThat(refusal.path("code").asText()).isEqualTo("INVALID_STATE");
    assertThat(refusal.path("retryable").asBoolean()).isFalse();
  }
  @Test void leaseRecoveryRefundsQuotaAndFencesPriorWorker() throws Exception {
    long id = submit(UUID.randomUUID().toString()); var first = store.claim(id); assertThat(store.claim(id)).isNull();
    store.progress(id, first.getLeaseToken(), 12, 100);
    var expired = jobs.findById(id).orElseThrow(); expired.setLeaseUntil(Instant.now().minusSeconds(1)); jobs.saveAndFlush(expired);
    var second = store.claim(id); assertThat(second.getAttempts()).isEqualTo(2); assertThat(usage()).isZero();
    assertThatThrownBy(() -> store.succeed(id, first.getLeaseToken(), "stale.csv", "")).isInstanceOf(IllegalStateException.class);
    store.progress(id, second.getLeaseToken(), 15, 110);
    call(post("/api/data-platform/jobs/" + id + "/cancel"), null, admin, 200);
    assertThat(usage()).isZero(); assertThat(jobs.findById(id).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    assertThatThrownBy(() -> store.renew(id, second.getLeaseToken())).isInstanceOf(IllegalStateException.class);
  }
  @Test void onlyOneCompetingWorkerClaimsAndDailyBudgetIsAtomic() throws Exception {
    long id = submit(UUID.randomUUID().toString()); ExecutorService threads = Executors.newFixedThreadPool(2);
    try {
      var results = threads.invokeAll(List.of(() -> store.claim(id), () -> store.claim(id)));
      assertThat(results.stream().filter(result -> { try { return result.get() != null; } catch (Exception e) { throw new RuntimeException(e); } }).count()).isEqualTo(1);
    } finally { threads.shutdownNow(); }
    var job = jobs.findById(id).orElseThrow(); store.progress(id, job.getLeaseToken(), 500, 100);
    long id2 = submit(UUID.randomUUID().toString()); var second = store.claim(id2);
    assertThatThrownBy(() -> store.progress(id2, second.getLeaseToken(), 101, 100)).isInstanceOf(IllegalStateException.class).hasMessageContaining("额度");
    assertThat(usage()).isEqualTo(500); assertThat(jobs.findById(id2).orElseThrow().getRowCount()).isZero();
    assertThatThrownBy(() -> store.progress(id, job.getLeaseToken(), 501, 100)).isInstanceOf(IllegalArgumentException.class);
  }
  @Test void versionDriftBeforeRunFailsWithoutPublishingArtifact() throws Exception {
    long id = submit(UUID.randomUUID().toString());
    // Jobs stored before V100 keep their original live-version gate.
    var legacy = jobs.findById(id).orElseThrow();
    legacy.setRetainedQuestionRevision(false);
    jobs.saveAndFlush(legacy);
    var changed = questions.findById(question).orElseThrow(); changed.setName("Changed"); questions.saveAndFlush(changed);
    runner.run(id); var job = jobs.findById(id).orElseThrow(); assertThat(job.getStatus()).isEqualTo("FAILED"); assertThat(job.getArtifactKey()).isNull(); assertThat(usage()).isZero();
  }

  @Test void retainsAuthorizedParametersAndFrozenVersionThroughEditAndRemoval() throws Exception {
    String report = "/api/data-platform/questions/" + question;
    var filter = new Filter("name", Operator.EQ, "default");
    var configured = new PreviewRequest(definition.context(), definition.fields(), List.of(filter), List.of(), 20);
    var presentation = new QuestionContract.Presentation(List.of("name"), Map.of());
    call(put(report), new QuestionContract.Form("Parameterized", "", dataset, configured,
        QuestionContract.Visibility.PRIVATE, null, 0L, presentation, null), admin, 200);
    String requestKey = UUID.randomUUID().toString();
    Map<String, Object> form = Map.of("version", 1, "requestKey", requestKey, "parameters", Map.of("name", ""));
    long id = call(post(report + "/exports"), form, admin, 200).path("id").asLong();
    assertThat(call(post(report + "/exports"), form, admin, 200).path("id").asLong()).isEqualTo(id);
    call(post(report + "/exports"), Map.of("version", 1, "requestKey", requestKey, "parameters", Map.of("name", "different")), admin, 409);
    call(post(report + "/exports"), Map.of("version", 1, "requestKey", UUID.randomUUID().toString(), "parameters", Map.of("invalid", "x")), admin, 400);
    call(post(report + "/exports"), Map.of("requestKey", UUID.randomUUID().toString()), admin, 400);
    call(put(report), new QuestionContract.Form("Changed", "", dataset, definition, QuestionContract.Visibility.PRIVATE, null, 1L, null, null), admin, 200);
    call(delete(report).param("version", "2"), null, admin, 200);
    assertThat(questions.findById(question)).isEmpty();
    approve(id);
    runner.run(id);
    var job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getQuestionVersion()).isOne();
    assertThat(job.getName()).isEqualTo("Parameterized");
    var frozen = json.readValue(job.getSpecJson(), ExecutionContract.Spec.class);
    assertThat(frozen.definition().filters()).containsExactly(filter.withValue(""));
    verify(factory).open(eq(dataset), eq(frozen.definition()), any(), any());
  }

  @Test void activeScheduleProtectsRemovalAndPausingPreservesHistory() throws Exception {
    long schedule = schedule();
    String report = "/api/data-platform/questions/" + question;
    assertThat(call(get(report + "/references"), null, admin, 200).path("activeSchedules").asLong()).isOne();
    call(delete(report).param("version", "0"), null, admin, 400);
    call(post("/api/data-platform/schedules/" + schedule + "/pause"), Map.of("version", 0), admin, 200);
    call(delete(report).param("version", "0"), null, admin, 200);
    assertThat(schedules.findById(schedule).orElseThrow().isEnabled()).isFalse();
  }
  @Test void scheduleIsVersionedNonoverlappingAndPausesOnDefinitionDrift() throws Exception {
    long id = schedule(); var due = schedules.findById(id).orElseThrow(); due.setNextRunAt(Instant.now().minusSeconds(3600)); schedules.saveAndFlush(due);
    scheduler.dispatch(id); assertThat(jobs.findAll()).hasSize(1); var current = schedules.findById(id).orElseThrow();
    assertThat(current.getNextRunAt()).isAfter(Instant.now()); scheduler.dispatch(id); assertThat(jobs.findAll()).hasSize(1);
    call(post("/api/data-platform/schedules/" + id + "/trigger"), Map.of("version", current.getVersion(), "requestKey", UUID.randomUUID().toString()), admin, 409);
    call(post("/api/data-platform/jobs/" + jobs.findAll().get(0).getId() + "/cancel"), null, admin, 200);
    var changed = questions.findById(question).orElseThrow(); changed.setName("New version"); questions.saveAndFlush(changed);
    current.setNextRunAt(Instant.now().minusSeconds(1)); schedules.saveAndFlush(current); scheduler.dispatch(id);
    assertThat(schedules.findById(id).orElseThrow().isEnabled()).isFalse(); assertThat(schedules.findById(id).orElseThrow().getFailure()).contains("重新校验");
    call(get("/api/data-platform/schedules").param("gameId", "" + game), null, other, 200);
  }
  @Test void filesExpireAndCancelledJobsNeverStart() throws Exception {
    long id = submit(UUID.randomUUID().toString()); call(post("/api/data-platform/jobs/" + id + "/cancel"), null, admin, 200); runner.run(id);
    assertThat(jobs.findById(id).orElseThrow().getAttempts()).isZero();
    long completed = submit(UUID.randomUUID().toString()); runner.run(completed);
    var job = jobs.findById(completed).orElseThrow(); job.setExpiresAt(Instant.now().minusSeconds(1)); jobs.saveAndFlush(job);
    call(get("/api/data-platform/jobs/" + completed + "/content"), null, admin, 409); store.expire(completed);
    assertThat(jobs.findById(completed).orElseThrow().getStatus()).isEqualTo("EXPIRED");
  }
  @Test void quotasAreSharedAcrossExportTypesAndRefundTheCorrectUtcDay() throws Exception {
    String today = com.gmweb.service.DailyExportQuota.today();
    String yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
    dailyQuota.reserve(1, yesterday, 600); dailyQuota.reserve(1, today, 100);
    try (var context = new com.gmweb.security.BackgroundExecutionContext(1L, game, null, "test")) {
      try (var reservation = presetQuota.reserve(400)) { reservation.commit(); }
      assertThatThrownBy(() -> presetQuota.reserve(101)).isInstanceOf(IllegalStateException.class);
    }
    dailyQuota.release(1, yesterday, 600);
    assertThat(jdbc.queryForObject("select used_rows from dataset_export_usage where tenant_id=1 and usage_day=?", Long.class, today)).isEqualTo(500);
    long id = submit(UUID.randomUUID().toString()); var job = store.claim(id);
    assertThatThrownBy(() -> store.progress(id, job.getLeaseToken(), 101, 100)).isInstanceOf(IllegalStateException.class);
    store.progress(id, job.getLeaseToken(), 100, 100);
    assertThat(usage()).isEqualTo(600);
  }
  private long usage() { return jdbc.queryForObject("select coalesce(sum(used_rows),0) from dataset_export_usage", Long.class); }
  private long schedule() throws Exception {
    return call(post("/api/data-platform/schedules"), new ExecutionContract.ScheduleForm("Daily", question, 0, 1440, true, Instant.now().plusSeconds(60), 0), admin, 200).path("id").asLong();
  }
  private long submit(String key) throws Exception {
    long id = call(post("/api/data-platform/questions/" + question + "/exports"), Map.of("version", 0, "requestKey", key), admin, 200).path("id").asLong();
    approve(id); // G-2：受理产生 PENDING；按已接受裁决链批准为合法冻结行后才可领取（幂等重提交为 ALREADY_DECIDED）
    return id;
  }
  private void approve(long id) {
    DatasetJob job = jobs.findById(id).orElseThrow();
    var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(approver, null, java.util.List.of());
    authentication.setDetails(1L);
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
    com.gmweb.security.TenantContext.set(1L);
    try {
      decisions.decide(new ExportApprovalDecisionCommand(id, ExportApprovalDecisionCommand.Verdict.APPROVE, job.getApprovalFingerprint()));
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
      com.gmweb.security.TenantContext.clear();
    }
  }
  private String registerUser(String role) {
    String username = "exec-" + UUID.randomUUID();
    User user = new User(); user.setUsername(username); user.setPassword(encoder.encode("execution-test-password")); user.setRole(role); user.setTenantId(1L); users.save(user);
    return username;
  }
  private String login(String role) throws Exception {
    return call(post("/api/auth/login"), Map.of("username", registerUser(role), "password", "execution-test-password"), null, 200).path("token").asText();
  }
  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus()).as("HTTP status; safe response: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\"")).isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
