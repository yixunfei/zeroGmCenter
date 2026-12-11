package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.repo.LegacyExportArtifactSql;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * H2 gate for the failure write: the database predicate, not a Java read-then-save, decides whether
 * a late failure may still turn the claimed job into FAILED.
 *
 * <p>Every case goes through the production entry {@link ExportJobService#failUnlessSucceeded} and a
 * real completion transaction, so the assertion is about the persisted row, its facts row, object
 * key, token and row count rather than about a call count.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:legacy-artifact-completion;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false",
      "app.scheduler.enabled=false",
      "app.scheduler.recovery.enabled=false",
      "app.platform.worker.fixed-delay-ms=3600000",
      "spring.task.scheduling.enabled=false",
      "app.platform.export.download-ttl-seconds=900"
    })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportFailureCasTest {
  @Autowired ExportJobService service;
  @Autowired LegacyExportArtifactCompletionService completion;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired LegacyExportArtifactFactRepository factRepository;
  @Autowired JdbcTemplate jdbc;
  @SpyBean LegacyExportArtifactSql sql;
  @MockBean AuthorizationService authorization;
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
    reset(sql);
    TenantContext.set(1L);
    TenantContext.setActor("owner");
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM tenants WHERE id <> 1");
  }

  @AfterEach
  void clear() {
    reset(sql);
    TenantContext.clear();
  }

  @Test
  void aCommittedCompletionIsNeverRewrittenByALateFailure() {
    long jobId = runningJob();
    LegacyExportArtifactDraft draft = draft(jobId, "exports/1/winner.csv");
    completion.complete(1L, jobId, draft, "winner");

    ExportJob observed = service.failUnlessSucceeded(1L, jobId, "late duplicate");

    assertThat(observed.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(status(jobId)).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(objectKey(jobId)).isEqualTo(draft.identity().objectKey());
    assertThat(downloadToken(jobId)).isEqualTo("winner");
    assertThat(rowCount(jobId)).isEqualTo(1);
    assertThat(artifactFactsId(jobId)).isNotNull();
    assertThat(factRows(jobId)).isEqualTo(1);
  }

  @Test
  void aLegalRunningFailureWinsAndKeepsItsTruncatedReason() {
    long jobId = runningJob();
    String reason = "x".repeat(2_000);

    ExportJob failed = service.failUnlessSucceeded(1L, jobId, reason);

    assertThat(failed.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(failed.getFailureReason()).hasSize(1_000);
    assertThat(status(jobId)).isEqualTo(ExportJob.FAILED);
    assertThat(failureReason(jobId)).hasSize(1_000);
    // The completion that was still in flight can no longer claim a row the failure already closed.
    assertThatThrownBy(() -> completion.complete(1L, jobId, draft(jobId, "exports/1/late.csv"), "late"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("not running");
    assertThat(factRows(jobId)).isZero();
    assertThat(objectKey(jobId)).isNull();
    assertThat(downloadToken(jobId)).isNull();
    assertThat(artifactFactsId(jobId)).isNull();
    assertThat(rowCount(jobId)).isZero();
  }

  @Test
  void aFailureWithoutAMessageUsesTheDefaultReason() {
    long jobId = runningJob();

    ExportJob failed = service.failUnlessSucceeded(1L, jobId, null);

    assertThat(failed.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(failureReason(jobId)).isEqualTo("export failed");
  }

  @Test
  void anExpiredCompletionIsNotDowngradedToFailed() {
    long jobId = runningJob();
    LegacyExportArtifactDraft draft = draft(jobId, "exports/1/expired.csv");
    completion.complete(1L, jobId, draft, "expired-token");
    jdbc.update("UPDATE export_jobs SET status='EXPIRED' WHERE id=?", jobId);

    ExportJob observed = service.failUnlessSucceeded(1L, jobId, "late observation failure");

    assertThat(observed.getStatus()).isEqualTo(ExportJob.EXPIRED);
    assertThat(status(jobId)).isEqualTo(ExportJob.EXPIRED);
    assertThat(objectKey(jobId)).isEqualTo(draft.identity().objectKey());
    assertThat(downloadToken(jobId)).isEqualTo("expired-token");
    assertThat(artifactFactsId(jobId)).isNotNull();
    assertThat(factRows(jobId)).isEqualTo(1);
  }

  @Test
  void aFailureWriteCannotCrossTenants() {
    long jobId = runningJob();

    assertThatThrownBy(() -> service.failUnlessSucceeded(2L, jobId, "cross tenant"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not found");

    assertThat(status(jobId)).isEqualTo(ExportJob.RUNNING);
    assertThat(failureReason(jobId)).isNull();
  }

  @Test
  void aFailureWaitingForItsWriteCannotRewriteACommittedCompletion() throws Exception {
    long jobId = runningJob();
    LegacyExportArtifactDraft draft = draft(jobId, "exports/1/race.csv");
    CountDownLatch failureEntered = new CountDownLatch(1);
    CountDownLatch releaseFailure = new CountDownLatch(1);
    CountDownLatch completionUpdated = new CountDownLatch(1);
    CountDownLatch releaseCompletion = new CountDownLatch(1);
    AtomicInteger failureWrites = new AtomicInteger(-1);
    doAnswer(
            invocation -> {
              failureEntered.countDown();
              await(releaseFailure);
              int updated = (int) invocation.callRealMethod();
              failureWrites.set(updated);
              return updated;
            })
        .when(sql)
        .markFailed(1L, jobId, "failure held before its real write");
    doAnswer(
            invocation -> {
              int updated = (int) invocation.callRealMethod();
              assertThat(updated).isOne();
              completionUpdated.countDown();
              await(releaseCompletion);
              return updated;
            })
        .when(sql)
        .markSucceeded(anyLong(), anyLong(), anyString(), anyInt(), anyString(), anyString(),
            anyLong(), anyLong());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<ExportJob> failing =
          pool.submit(() -> service.failUnlessSucceeded(1L, jobId, "failure held before its real write"));
      assertThat(failureEntered.await(10, TimeUnit.SECONDS)).isTrue();
      Future<ExportJob> completing =
          pool.submit(() -> completion.complete(1L, jobId, draft, "race-token"));
      assertThat(completionUpdated.await(10, TimeUnit.SECONDS)).isTrue();
      // Commit the real completion before allowing the already-entered failure call to write.
      releaseCompletion.countDown();
      ExportJob completed = completing.get(30, TimeUnit.SECONDS);
      releaseFailure.countDown();
      ExportJob observed = failing.get(30, TimeUnit.SECONDS);
      assertThat(failureWrites).hasValue(0);
      assertThat(observed.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
      assertThat(completed.getArtifactFactsId()).isNotNull();
    } finally {
      releaseCompletion.countDown();
      releaseFailure.countDown();
      pool.shutdownNow();
      assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(status(jobId)).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(objectKey(jobId)).isEqualTo(draft.identity().objectKey());
    assertThat(downloadToken(jobId)).isEqualTo("race-token");
    assertThat(rowCount(jobId)).isEqualTo(1);
    assertThat(artifactFactsId(jobId)).isNotNull();
    assertThat(factRows(jobId)).isEqualTo(1);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while controlling the failure/completion race", e);
    }
  }

  private long runningJob() {
    jdbc.update(
        "INSERT INTO export_jobs"
            + "(tenant_id,query_key,format,status,approval_state,row_count,download_count,created_at,updated_at)"
            + " VALUES(1,'audit','CSV',?,'NOT_REQUIRED',0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
        ExportJob.RUNNING);
    return jdbc.queryForObject(
        "SELECT MAX(id) FROM export_jobs WHERE tenant_id=1 AND query_key='audit'", Long.class);
  }

  private LegacyExportArtifactDraft draft(long jobId, String objectKey) {
    ExportJob job = new ExportJob();
    job.setId(jobId);
    job.setTenantId(1L);
    job.setQueryKey("audit");
    job.setFormat("CSV");
    return factory.capture(
        job,
        definition(),
        ExportProjectionPlan.of(
            ExportProjectionPlan.CURRENT_VERSION,
            List.of(
                new ExportColumnRule(
                    "action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT))),
        List.of("action"),
        Map.of("page", 0),
        Map.of("pageSize", 20),
        new LegacyExportArtifactFacts.ArtifactScope(
            new LegacyArtifactScope(null, null, null), null, null, null),
        objectKey,
        "tenant-1-export-" + jobId,
        "action\r\nkept-1\r\n".getBytes(StandardCharsets.UTF_8),
        1);
  }

  private ResolvedDefinition definition() {
    QueryDefinition entity = new QueryDefinition();
    entity.setId(5L);
    entity.setTenantId(1L);
    entity.setVersion(0L);
    entity.setQueryKey("audit");
    entity.setSourceKind("JPA");
    entity.setSourceRef("audit-logs");
    entity.setStatus("PUBLISHED");
    entity.setExportAllowed(true);
    entity.setDefinitionJson("{\"fields\":[\"action\"]}");
    return ResolvedDefinition.of(entity);
  }

  private String status(long jobId) {
    return text(jobId, "status");
  }

  private String objectKey(long jobId) {
    return text(jobId, "object_key");
  }

  private String downloadToken(long jobId) {
    return text(jobId, "download_token");
  }

  private String failureReason(long jobId) {
    return text(jobId, "failure_reason");
  }

  private Integer rowCount(long jobId) {
    return jdbc.queryForObject("SELECT row_count FROM export_jobs WHERE id=?", Integer.class, jobId);
  }

  private Long artifactFactsId(long jobId) {
    return jdbc.queryForObject(
        "SELECT artifact_facts_id FROM export_jobs WHERE id=?", Long.class, jobId);
  }

  private String text(long jobId, String column) {
    return jdbc.queryForObject(
        "SELECT " + column + " FROM export_jobs WHERE id=?", String.class, jobId);
  }

  private int factRows(long jobId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM legacy_export_artifact_facts WHERE export_job_id=?",
        Integer.class,
        jobId);
  }
}
