package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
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
 * Worker-level gate: a generated legacy artifact and its facts are captured from the same receipt,
 * the same plan and the same encoded bytes, and every capture failure happens before the object
 * write.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:legacy-artifact-capture;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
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
class LegacyExportArtifactCaptureIntegrationTest {
  @Autowired ExportJobService service;
  @Autowired LegacyArtifactScopeCapture scopeCapture;
  @Autowired QueryDefinitionRepository definitions;
  @Autowired ExportJobRepository jobs;
  @Autowired LegacyExportArtifactFactRepository factRepository;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @SpyBean LegacyExportProjection projection;
  @SpyBean QueryEngineService queries;
  @SpyBean LegacyExportArtifactCompletionService completion;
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
    reset(projection, queries, objectStore, quotas, completion);
    TenantContext.set(1L);
    TenantContext.setActor("owner");
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    jdbc.update("DELETE FROM field_policies");
    jdbc.update("DELETE FROM query_definitions");
    jdbc.update("DELETE FROM zone");
    jdbc.update("DELETE FROM game_environments");
    jdbc.update("DELETE FROM games");
    jdbc.update("DELETE FROM tenants WHERE id <> 1");
  }

  @AfterEach
  void clear() {
    reset(projection, queries, completion);
    TenantContext.clear();
  }

  @Test
  void csvFactsAgreeWithTheCapturedBytesAndTheReceipt() throws Exception {
    definition("capture-csv");
    ExportJob job = jobWithRows("capture-csv", "kept-1", "kept-2", "kept-3");

    byte[] bytes = run(job, "text/csv");

    LegacyExportArtifactFacts facts = factsOf(job.getId());
    assertThat(facts.identity().tenantId()).isEqualTo(1L);
    assertThat(facts.identity().exportJobId()).isEqualTo(job.getId());
    assertThat(facts.identity().queryKey()).isEqualTo("capture-csv");
    assertThat(facts.identity().format()).isEqualTo("CSV");
    assertThat(facts.identity().objectKey()).isEqualTo(stored(job.getId()).getObjectKey());
    assertThat(facts.identity().watermark()).isEqualTo("tenant-1-export-" + job.getId());
    assertThat(facts.definition().queryKey()).isEqualTo("capture-csv");
    assertThat(facts.definition().sourceKind()).isEqualTo(QuerySourceKind.JPA);
    assertThat(facts.definition().sourceRef()).isEqualTo("audit-logs");
    assertThat(facts.projection().columns()).containsExactly("action");
    assertThat(facts.projection().rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(facts.projection().planSha256())
        .isEqualTo(ExportProjectionPlan.of(1, facts.projection().rules()).planSha256());
    assertThat(facts.content().sha256())
        .isEqualTo(ExportProjectionPlan.sha256(bytes));
    assertThat(facts.content().length()).isEqualTo(bytes.length);
    assertThat(facts.content().contentType()).isEqualTo("text/csv");
    assertThat(facts.generation().request()).isEmpty();
    Map<String, Object> hints = facts.generation().hints();
    assertThat(((Number) hints.get("page")).intValue()).isZero();
    assertThat(((Number) hints.get("pageSize")).intValue()).isEqualTo(20);
    assertThat(hints)
        .containsEntry("connector", "JPA")
        .containsEntry("columns", List.of("action"))
        .containsEntry("candidateColumns", List.of("action"));
    assertThat(new String(bytes, StandardCharsets.UTF_8)).contains("kept-1").contains("kept-3");
    assertThat(stored(job.getId()).getRowCount()).isEqualTo(3);
    assertThat(json.writeValueAsString(stored(job.getId())))
        .as("the facts link is internal and must not change the job JSON contract")
        .doesNotContain("artifactFactsId");
  }

  @Test
  void jsonFactsRecordTheJsonContentType() {
    definition("capture-json");
    ExportJob job = jobWithFormat("capture-json", "JSON", "kept-1");

    byte[] bytes = run(job, "application/json");

    LegacyExportArtifactFacts facts = factsOf(job.getId());
    assertThat(facts.identity().format()).isEqualTo("JSON");
    assertThat(facts.content().contentType()).isEqualTo("application/json");
    assertThat(facts.content().sha256()).isEqualTo(ExportProjectionPlan.sha256(bytes));
    assertThat(new String(bytes, StandardCharsets.UTF_8)).contains("\"action\"");
  }

  @Test
  void zeroRowsStillPersistEveryColumnRuleAndTheExactHeaderBytes() {
    definition("capture-empty");
    ExportJob job = jobWithRows("capture-empty");

    byte[] bytes = run(job, "text/csv");

    LegacyExportArtifactFacts facts = factsOf(job.getId());
    assertThat(facts.content().length()).isEqualTo(bytes.length);
    assertThat(facts.content().sha256()).isEqualTo(ExportProjectionPlan.sha256(bytes));
    assertThat(facts.projection().columns()).containsExactly("action");
    assertThat(facts.projection().rules()).hasSize(1);
    assertThat(stored(job.getId()).getRowCount()).isZero();
    assertThat(new String(bytes, StandardCharsets.UTF_8)).doesNotContain("kept-");
  }

  @Test
  void aDefinitionChangedAfterResolutionDoesNotRewriteTheFacts() {
    definition("capture-definition");
    ExportJob job = jobWithRows("capture-definition", "kept-1");
    AtomicReference<ResolvedDefinition> receipt = new AtomicReference<>();
    doAnswer(
            invocation -> {
              ResolvedDefinition resolved = (ResolvedDefinition) invocation.callRealMethod();
              receipt.set(resolved);
              jdbc.update(
                  "UPDATE query_definitions SET definition_json=?, version=version+1 WHERE id=?",
                  "{\"fields\":[\"action\"],\"changed\":true}",
                  resolved.id());
              return resolved;
            })
        .when(queries)
        .resolveForExport("capture-definition");

    run(job, "text/csv");

    LegacyExportArtifactFacts facts = factsOf(job.getId());
    assertThat(receipt.get()).isNotNull();
    assertThat(facts.definition().id()).isEqualTo(receipt.get().id());
    assertThat(facts.definition().version()).isEqualTo(receipt.get().version());
    assertThat(facts.definition().specSha256()).isEqualTo(receipt.get().specSha256());
    assertThat(queries.resolveForExport("capture-definition").specSha256())
        .as("the stored definition really changed after the receipt")
        .isNotEqualTo(facts.definition().specSha256());
  }

  @Test
  void aPolicyChangedAfterThePlanDoesNotRewriteTheFactsOrTheBytes() {
    definition("capture-policy");
    long policyId = policy("action", true, false, null);
    ExportJob job = jobWithRows("capture-policy", "kept-1");
    doAnswer(
            invocation -> {
              ExportProjectionPlan plan = (ExportProjectionPlan) invocation.callRealMethod();
              jdbc.update(
                  "UPDATE field_policies SET masked=TRUE, mask_pattern='FULL' WHERE id=?", policyId);
              return plan;
            })
        .when(projection)
        .plan(any(), any());

    byte[] bytes = run(job, "text/csv");

    LegacyExportArtifactFacts facts = factsOf(job.getId());
    assertThat(facts.projection().rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(new String(bytes, StandardCharsets.UTF_8))
        .contains("kept-1")
        .doesNotContain("[REDACTED]");
    assertThat(
            projection
                .plan("audit-logs", List.of("action"))
                .rules()
                .get(0)
                .effect())
        .as("the later policy change is real and only affects a new capture")
        .isEqualTo(ExportColumnRule.MASKED);
  }

  @Test
  void allNullValueKeepsTheMaskedRuleAndWritesAnEmptyCell() {
    definition("capture-null");
    policy("action", true, true, "FULL");
    ExportJob job = jobWithRows("capture-null");
    jdbc.update(
        "INSERT INTO audit_logs(tenant_id,operator,action,created_at)"
            + " VALUES(1,'owner',NULL,DATEADD('SECOND',-2,CURRENT_TIMESTAMP))");

    byte[] bytes = run(job, "text/csv");

    LegacyExportArtifactFacts facts = factsOf(job.getId());
    assertThat(facts.projection().rules().get(0).effect()).isEqualTo(ExportColumnRule.MASKED);
    assertThat(facts.projection().rules().get(0).pattern()).isEqualTo("FULL");
    assertThat(new String(bytes, StandardCharsets.UTF_8)).contains("\"\"");
  }

  @Test
  void environmentAndZoneScopesAreCapturedWithTheirParentRelations() {
    long gameId = game("capture-game");
    long environmentId = environment(gameId, "capture-env");
    long zoneId = zone(1L, gameId, environmentId, "capture-zone");
    definition("capture-scope-env");
    ExportJob job = jobInScope("capture-scope-env", null, environmentId, null);
    run(job, "text/csv");

    LegacyExportArtifactFacts environmentFacts = factsOf(job.getId());
    assertThat(environmentFacts.scope().environmentGameId()).isEqualTo(gameId);
    assertThat(environmentFacts.scope().scope().environmentId()).isEqualTo(environmentId);
    assertThat(environmentFacts.scope().zoneEnvironmentId()).isNull();

    definition("capture-scope-zone");
    ExportJob zoneJob = jobInScope("capture-scope-zone", null, null, zoneId);
    run(zoneJob, "text/csv");

    LegacyExportArtifactFacts zoneFacts = factsOf(zoneJob.getId());
    assertThat(zoneFacts.scope().zoneGameId()).isEqualTo(gameId);
    assertThat(zoneFacts.scope().zoneEnvironmentId()).isEqualTo(environmentId);
    assertThat(zoneFacts.scope().scope().zoneId()).isEqualTo(zoneId);
    assertThat(zoneFacts.scope().environmentGameId()).isNull();
  }

  @Test
  void captureFailsClosedForMissingCrossTenantAndContradictoryParents() {
    jdbc.update(
        "INSERT INTO tenants(id,tenant_key,name,status) VALUES(2,'qa-2','QA 2','ACTIVE')");
    long gameId = game("capture-guard-game");
    long environmentId = environment(gameId, "capture-guard-env");
    long otherGameId = game("capture-other-game");
    long otherEnvironment = environment(otherGameId, "capture-other-env");
    long crossTenantZone = zone(2L, gameId, environmentId, "capture-cross-zone");
    long contradictoryZone = zone(1L, otherGameId, environmentId, "capture-contradiction-zone");

    assertThatThrownBy(
            () -> scopeCapture.capture(1L, new LegacyArtifactScope(null, 999_999L, null)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("environment");
    assertThatThrownBy(
            () -> scopeCapture.capture(1L, new LegacyArtifactScope(null, null, crossTenantZone)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("zone");
    assertThatThrownBy(
            () -> scopeCapture.capture(1L, new LegacyArtifactScope(null, null, contradictoryZone)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("game");
    assertThatThrownBy(
            () ->
                scopeCapture.capture(
                    1L, new LegacyArtifactScope(gameId, otherEnvironment, null)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("environment");
  }

  @Test
  void aMissingEnvironmentFailsTheJobBeforeTheObjectWrite() {
    definition("capture-missing-env");
    ExportJob job = jobInScope("capture-missing-env", null, 999_999L, null);

    ExportJob failed = service.run(job.getId());

    assertThat(failed.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(failed.getFailureReason()).contains("environment");
    verify(objectStore, never()).put(anyString(), any(), anyString());
    assertThat(factRows(job.getId())).isZero();
  }

  @Test
  void anObjectStoreFailureLeavesNoFactsAndReleasesTheQuota() {
    definition("capture-put-failure");
    ExportJob job = jobWithRows("capture-put-failure", "kept-1");
    doThrow(new IllegalStateException("storage unavailable"))
        .when(objectStore)
        .put(anyString(), any(), anyString());

    ExportJob failed = service.run(job.getId());

    assertThat(failed.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(failed.getFailureReason()).contains("storage unavailable");
    assertThat(factRows(job.getId())).isZero();
    assertThat(failed.getObjectKey()).isNull();
    verify(quotas).release(eq(1L), anyString(), eq(1L));
  }

  @Test
  void aCompletionFailureLeavesNoArtifactAndReleasesTheQuota() {
    definition("capture-completion-failure");
    ExportJob job = jobWithRows("capture-completion-failure", "kept-1");
    doThrow(new IllegalStateException("completion transaction failed"))
        .when(completion)
        .complete(anyLong(), anyLong(), any(), anyString());

    ExportJob failed = service.run(job.getId());

    assertThat(failed.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(failed.getFailureReason()).contains("completion transaction failed");
    assertThat(factRows(job.getId())).isZero();
    assertThat(failed.getObjectKey()).isNull();
    assertThat(failed.getDownloadToken()).isNull();
    assertThat(failed.getArtifactFactsId()).isNull();
    verify(quotas).release(eq(1L), anyString(), eq(1L));
  }

  @Test
  void aQuotaFailureLeavesNoArtifactAndNoFacts() {
    definition("capture-quota-failure");
    ExportJob job = jobWithRows("capture-quota-failure", "kept-1");
    doThrow(new IllegalStateException("quota exceeded"))
        .when(quotas)
        .reserve(anyLong(), anyString(), anyLong());

    ExportJob failed = service.run(job.getId());

    assertThat(failed.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(failed.getFailureReason()).contains("quota exceeded");
    verify(objectStore, never()).put(anyString(), any(), anyString());
    assertThat(factRows(job.getId())).isZero();
  }

  private byte[] run(ExportJob job, String contentType) {
    clearInvocations(objectStore);
    ExportJob result = service.run(job.getId());
    assertThat(result.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objectStore).put(anyString(), bytes.capture(), eq(contentType));
    return bytes.getValue();
  }

  private LegacyExportArtifactFacts factsOf(long jobId) {
    LegacyExportArtifactFact row =
        factRepository.findByTenantIdAndExportJobId(1L, jobId).orElseThrow();
    return LegacyExportArtifactFactsCodec.decode(
        new LegacyExportArtifactPayload(
            row.getPayloadJson().getBytes(StandardCharsets.UTF_8), row.getPayloadSha256()));
  }

  private int factRows(long jobId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM legacy_export_artifact_facts WHERE export_job_id=?",
        Integer.class,
        jobId);
  }

  private ExportJob stored(long jobId) {
    return jobs.findByTenantIdAndId(1L, jobId).orElseThrow();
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

  private long policy(String field, boolean enabled, boolean masked, String pattern) {
    jdbc.update(
        "INSERT INTO field_policies(tenant_id,resource_kind,field_name,enabled,masked,mask_pattern)"
            + " VALUES(1,'audit-logs',?,?,?,?)",
        field,
        enabled,
        masked,
        pattern);
    return jdbc.queryForObject(
        "SELECT id FROM field_policies WHERE tenant_id=1 AND resource_kind='audit-logs' AND field_name=?",
        Long.class,
        field);
  }

  private long game(String key) {
    jdbc.update(
        "INSERT INTO games(tenant_id,game_key,name,platforms,status,enabled)"
            + " VALUES(1,?,?,'PC','ACTIVE',TRUE)",
        key,
        key);
    return jdbc.queryForObject(
        "SELECT id FROM games WHERE tenant_id=1 AND game_key=?", Long.class, key);
  }

  private long environment(long gameId, String key) {
    jdbc.update(
        "INSERT INTO game_environments(tenant_id,game_id,environment_key,name,stage,status,enabled)"
            + " VALUES(1,?,?,?,'DEV','ACTIVE',TRUE)",
        gameId,
        key,
        key);
    return jdbc.queryForObject(
        "SELECT id FROM game_environments WHERE tenant_id=1 AND environment_key=?",
        Long.class,
        key);
  }

  private long zone(long tenantId, long gameId, Long environmentId, String name) {
    jdbc.update(
        "INSERT INTO zone(tenant_id,name,game_id,environment_id,status) VALUES(?,?,?,?,'ACTIVE')",
        tenantId,
        name,
        gameId,
        environmentId);
    return jdbc.queryForObject("SELECT id FROM zone WHERE name=?", Long.class, name);
  }

  private ExportJob accepted(String key) {
    return accepted(key, "CSV");
  }

  private ExportJob accepted(String key, String format) {
    ExportJob job = service.request(key, Map.of(), format, "owner");
    service.approve(job.getId(), true, "approver");
    return jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
  }

  private ExportJob jobWithRows(String key, String... actions) {
    return jobWithFormat(key, "CSV", actions);
  }

  private ExportJob jobWithFormat(String key, String format, String... actions) {
    ExportJob job = accepted(key, format);
    jdbc.update("DELETE FROM audit_logs");
    for (String action : actions)
      jdbc.update(
          "INSERT INTO audit_logs(tenant_id,operator,action,created_at)"
              + " VALUES(1,'owner',?,DATEADD('SECOND',-2,CURRENT_TIMESTAMP))",
          action);
    return job;
  }

  private ExportJob jobInScope(String key, Long gameId, Long environmentId, Long zoneId) {
    TenantContext.setGame(gameId);
    TenantContext.setEnvironment(environmentId);
    TenantContext.setZone(zoneId);
    try {
      return accepted(key);
    } finally {
      TenantContext.setGame(null);
      TenantContext.setEnvironment(null);
      TenantContext.setZone(null);
    }
  }
}
