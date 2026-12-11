package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.gmweb.model.DecryptionGrant;
import com.gmweb.model.ExportJob;
import com.gmweb.model.FieldPolicy;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * H2 gate for the legacy export projection slice: the worker captures one column plan from the
 * execution receipt after the final columns are known, applies it to every row, and a later policy
 * change only affects the next capture.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:legacy-projection-plan;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false",
      "app.scheduler.enabled=false",
      "app.scheduler.recovery.enabled=false",
      "app.platform.worker.fixed-delay-ms=3600000",
      "spring.task.scheduling.enabled=false"
    })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportProjectionIntegrationTest {
  @Autowired ExportJobService service;
  @Autowired QueryDefinitionRepository definitions;
  @Autowired ExportJobRepository jobs;
  @Autowired FieldPolicyRepository policies;
  @Autowired FieldPolicyService fieldPolicyService;
  @Autowired DecryptionGrantRepository grants;
  @Autowired JdbcTemplate jdbc;
  @SpyBean LegacyExportProjection projection;
  @SpyBean QueryEngineService queries;
  @MockBean AuthorizationService authorization;
  @SpyBean LegacyExportExecutionSubjectService subject;
  @MockBean ObjectStore objectStore;
  @MockBean DailyExportQuota quotas;
  @MockBean MetricsService metrics;
  @MockBean DataSourceRepository dataSources;
  @MockBean DataSourceExecutionService execution;
  @MockBean CommandWorker commandWorker;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;

  @BeforeEach
  void clean() {
    org.mockito.Mockito.doReturn(LegacyExportExecutionSubjectService.Decision.ALLOWED)
        .when(subject).review(any(), any(), any(), any());
    reset(projection, queries);
    TenantContext.set(1L);
    TenantContext.setActor("owner");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    jdbc.update("DELETE FROM field_policies");
    jdbc.update("DELETE FROM query_definitions");
    jdbc.update("DELETE FROM tenants WHERE id <> 1");
  }

  @AfterEach
  void clear() {
    reset(projection, queries);
    TenantContext.clear();
  }

  @Test
  void workerCapturesOnePlanFromTheReceiptSourceBeforeTheFirstRow() {
    QueryDefinition definition = definition("projection-receipt");
    ExportJob job = jobWithRows("projection-receipt", "kept-1", "kept-2", "kept-3");

    AtomicReference<ResolvedDefinition> captured = new AtomicReference<>();
    doAnswer(
            invocation -> {
              ResolvedDefinition value = (ResolvedDefinition) invocation.callRealMethod();
              captured.set(value);
              jdbc.update(
                  "UPDATE query_definitions SET source_ref='players' WHERE id=?",
                  definition.getId());
              return value;
            })
        .when(queries)
        .resolveForExport("projection-receipt");
    clearInvocations(projection, queries);

    String csv = runCsv(job);

    verify(projection, times(1)).plan(eq("audit-logs"), eq(List.of("action")));
    verify(projection, times(3)).apply(any(), any());
    assertThat(captured.get().sourceRef()).isEqualTo("audit-logs");
    assertThat(csv).contains("kept-1").contains("kept-2").contains("kept-3");
  }

  @Test
  void policyChangeAfterTheFirstRowKeepsTheCapturedClearRule() {
    definition("projection-clear");
    FieldPolicy policy = policy("action", true, false, null);
    ExportJob job = jobWithRows("projection-clear", "kept-1", "kept-2", "kept-3");
    afterFirstRow(
        () ->
            jdbc.update(
                "UPDATE field_policies SET masked=TRUE, mask_pattern='FULL' WHERE id=?",
                policy.getId()));
    clearInvocations(projection);

    String csv = runCsv(job);

    verify(projection, times(1)).plan(eq("audit-logs"), eq(List.of("action")));
    assertThat(csv)
        .doesNotContain("[REDACTED]")
        .contains("kept-1")
        .contains("kept-2")
        .contains("kept-3");
    ExportProjectionPlan next = projection.plan("audit-logs", List.of("action"));
    assertThat(next.rules().get(0).effect()).isEqualTo(ExportColumnRule.MASKED);
    assertThat(next.rules().get(0).pattern()).isEqualTo("FULL");
  }

  @Test
  void patternChangeAfterTheFirstRowKeepsTheCapturedPhoneRule() {
    definition("projection-phone");
    FieldPolicy policy = policy("action", true, true, "PHONE");
    ExportJob job = jobWithRows("projection-phone", "13800138000", "13900139000");
    afterFirstRow(
        () ->
            jdbc.update(
                "UPDATE field_policies SET mask_pattern='EMAIL' WHERE id=?", policy.getId()));
    clearInvocations(projection);

    String csv = runCsv(job);

    assertThat(csv).contains("****8000").contains("****9000").doesNotContain("@");
    ExportProjectionPlan next = projection.plan("audit-logs", List.of("action"));
    assertThat(next.rules().get(0).pattern()).isEqualTo("EMAIL");
  }

  @Test
  void deletingThePolicyAfterCaptureKeepsTheCapturedMask() {
    definition("projection-delete");
    FieldPolicy policy = policy("action", true, true, "FULL");
    ExportJob job = jobWithRows("projection-delete", "kept-1", "kept-2");
    afterFirstRow(
        () -> jdbc.update("DELETE FROM field_policies WHERE id=?", policy.getId()));
    clearInvocations(projection);

    String csv = runCsv(job);

    assertThat(csv).contains("[REDACTED]").doesNotContain("kept-1");
    ExportProjectionPlan next = projection.plan("audit-logs", List.of("action"));
    assertThat(next.rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(next.rules().get(0).policyState()).isEqualTo(ExportColumnRule.ABSENT);
  }

  @Test
  void disablingThePolicyAfterCaptureKeepsTheCapturedMask() {
    definition("projection-disable");
    FieldPolicy policy = policy("action", true, true, "FULL");
    ExportJob job = jobWithRows("projection-disable", "kept-1", "kept-2");
    afterFirstRow(
        () ->
            jdbc.update("UPDATE field_policies SET enabled=FALSE WHERE id=?", policy.getId()));
    clearInvocations(projection);

    String csv = runCsv(job);

    assertThat(csv).contains("[REDACTED]").doesNotContain("kept-1");
    ExportProjectionPlan next = projection.plan("audit-logs", List.of("action"));
    assertThat(next.rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(next.rules().get(0).policyState()).isEqualTo(ExportColumnRule.DISABLED);
  }

  @Test
  void disabledPolicyBeforeCaptureRendersCleartext() {
    definition("projection-disabled");
    policy("action", false, true, "FULL");
    ExportJob job = jobWithRows("projection-disabled", "kept-1");

    String csv = runCsv(job);

    assertThat(csv).contains("kept-1").doesNotContain("[REDACTED]");
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));
    assertThat(plan.rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(plan.rules().get(0).policyState()).isEqualTo(ExportColumnRule.DISABLED);
  }

  @Test
  void zeroRowExportStillCapturesEveryColumnRule() {
    definition("projection-empty");
    policy("action", true, true, "FULL");
    ExportJob job = jobWithRows("projection-empty");

    String csv = runCsv(job);

    verify(projection, times(1)).plan(eq("audit-logs"), eq(List.of("action")));
    verify(projection, never()).apply(any(), any());
    List<String> lines = csv.lines().toList();
    assertThat(lines).hasSize(2);
    assertThat(lines.get(1)).isEqualTo("\"action\"");
  }

  @Test
  void allNullColumnKeepsTheMaskedRuleAndWritesEmptyBytes() {
    definition("projection-null");
    policy("action", true, true, "FULL");
    ExportJob job = jobWithRows("projection-null");
    jdbc.update(
        "INSERT INTO audit_logs(tenant_id,operator,action,created_at)"
            + " VALUES(1,'owner',NULL,DATEADD('SECOND',-2,CURRENT_TIMESTAMP))");

    String csv = runCsv(job);

    List<String> lines = csv.lines().toList();
    assertThat(lines).hasSize(3);
    assertThat(lines.get(2)).isEqualTo("\"\"");
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));
    assertThat(plan.rules().get(0).effect()).isEqualTo(ExportColumnRule.MASKED);
    assertThat(plan.rules().get(0).pattern()).isEqualTo("FULL");
  }

  @Test
  void activeGrantLiftsTheInteractiveDecisionButNotTheExportRule() {
    definition("projection-grant");
    FieldPolicy policy = policy("action", true, true, "FULL");
    DecryptionGrant grant = new DecryptionGrant();
    grant.setTenantId(1L);
    grant.setFieldPolicyId(policy.getId());
    grant.setResourceKind("audit-logs");
    grant.setResourceId("artifact-1");
    grant.setReason("incident review");
    grant.setGrantedTo("owner");
    grant.setApprovedBy("approver");
    grant.setStatus("APPROVED");
    grant.setExpiresAt(Instant.now().plusSeconds(3600));
    grants.save(grant);
    ExportJob job = jobWithRows("projection-grant", "kept-1");

    assertThat(
            fieldPolicyService.decide("audit-logs", "action", FieldPolicyService.Action.EXPORT).masked())
        .as("an approved grant lifts masking for interactive decisions")
        .isFalse();

    String csv = runCsv(job);

    assertThat(csv).contains("[REDACTED]").doesNotContain("kept-1");
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));
    assertThat(plan.rules().get(0).effect()).isEqualTo(ExportColumnRule.MASKED);
  }

  @Test
  void planFailureFailsTheJobWithoutArtifactOrSuccessAudit() {
    definition("projection-failure");
    ExportJob job = jobWithRows("projection-failure", "kept-1");
    doThrow(new IllegalStateException("policy store unavailable"))
        .when(projection)
        .plan(any(), any());

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(result.getFailureReason()).contains("policy store unavailable");
    verify(objectStore, never()).put(anyString(), any(), anyString());
    assertThat(successAuditCount(job.getId())).isZero();
  }

  private QueryDefinition definition(String key) {
    QueryDefinition definition = new QueryDefinition();
    definition.setTenantId(1L);
    definition.setQueryKey(key);
    definition.setName(key);
    definition.setSourceKind("JPA");
    definition.setSourceRef("audit-logs");
    definition.setDefinitionJson("{\"fields\":[\"action\"]}");
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    return definitions.save(definition);
  }

  private FieldPolicy policy(String field, boolean enabled, boolean masked, String pattern) {
    FieldPolicy policy = new FieldPolicy();
    policy.setTenantId(1L);
    policy.setResourceKind("audit-logs");
    policy.setFieldName(field);
    policy.setEnabled(enabled);
    policy.setMasked(masked);
    policy.setMaskPattern(pattern);
    return policies.save(policy);
  }

  private void row(String action) {
    jdbc.update(
        "INSERT INTO audit_logs(tenant_id,operator,action,created_at)"
            + " VALUES(1,'owner',?,DATEADD('SECOND',-2,CURRENT_TIMESTAMP))",
        action);
  }

  /** Real policy change applied after the first row has been rendered by the frozen plan. */
  private void afterFirstRow(Runnable change) {
    AtomicInteger rendered = new AtomicInteger();
    doAnswer(
            invocation -> {
              Object row = invocation.callRealMethod();
              if (rendered.incrementAndGet() == 1) change.run();
              return row;
            })
        .when(projection)
        .apply(any(), any());
  }

  private ExportJob accepted(String key) {
    ExportJob job = service.request(key, Map.of(), "CSV", "owner");
    service.approve(job.getId(), true, "approver");
    return jobs.findByTenantIdAndId(TenantContext.require(), job.getId()).orElseThrow();
  }

  /**
   * Accepts the job, drops the audit rows the request/approval just wrote, then seeds artifact rows.
   * The audit source and the audit sink are the same test table, so this keeps row counts exact.
   */
  private ExportJob jobWithRows(String key, String... actions) {
    ExportJob job = accepted(key);
    jdbc.update("DELETE FROM audit_logs");
    for (String action : actions) row(action);
    return job;
  }

  private String runCsv(ExportJob job) {
    ExportJob result = service.run(job.getId());
    assertThat(result.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objectStore).put(anyString(), bytes.capture(), eq("text/csv"));
    return new String(bytes.getValue(), StandardCharsets.UTF_8);
  }

  private int successAuditCount(long id) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_SUCCEEDED' AND detail LIKE ?",
        Integer.class,
        "exportJobId=" + id + ",%");
  }
}
