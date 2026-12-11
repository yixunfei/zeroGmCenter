package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.repo.LegacyExportArtifactSql;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
 * H2 gate for the single completion transaction: facts insert, job link and SUCCEEDED commit
 * together, a duplicate or concurrent completion cannot overwrite the winner, and a failure after
 * the facts insert leaves no persisted artifact.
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
class LegacyExportArtifactCompletionTest {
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
  void oneTransactionPersistsDecodableFactsAndCompletesTheJob() {
    long jobId = runningJob("audit", "CSV");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS"
                    + " WHERE CONSTRAINT_NAME='UQ_LEGACY_ARTIFACT_FACTS_JOB'",
                Integer.class))
        .as("the unique (tenant, job) key is the real duplicate guard")
        .isEqualTo(1);
    LegacyExportArtifactDraft draft = draft(jobId, "audit", "CSV", "exports/1/" + jobId + "-a.csv");

    ExportJob completed = completion.complete(1L, jobId, draft, "token-1");

    assertThat(completed.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(completed.getObjectKey()).isEqualTo(draft.identity().objectKey());
    assertThat(completed.getWatermark()).isEqualTo(draft.identity().watermark());
    assertThat(completed.getRowCount()).isEqualTo(1);
    assertThat(completed.getDownloadToken()).isEqualTo("token-1");
    assertThat(completed.getArtifactFactsId()).isNotNull();

    LegacyExportArtifactFact row =
        factRepository.findByTenantIdAndExportJobId(1L, jobId).orElseThrow();
    assertThat(row.getId()).isEqualTo(completed.getArtifactFactsId());
    assertThat(row.getSchemaVersion()).isEqualTo(LegacyExportArtifactFacts.SCHEMA_VERSION);
    assertThat(row.getGeneratedAt().getNano() % 1_000)
        .as("the database clock stores microseconds, not fabricated nanoseconds")
        .isZero();
    assertThat(completed.getTokenExpiresAt())
        .as("the database clock computes the deadline in the same transaction")
        .isBetween(
            row.getGeneratedAt().plusSeconds(900),
            row.getGeneratedAt().plusSeconds(905));
    // The entity mapping and a raw JDBC read must decode the SQL-written instants identically.
    assertThat(completed.getTokenExpiresAt())
        .isEqualTo(
            jdbc.queryForObject(
                    "SELECT token_expires_at FROM export_jobs WHERE id=?",
                    java.sql.Timestamp.class,
                    jobId)
                .toInstant());
    assertThat(completed.getUpdatedAt())
        .isEqualTo(
            jdbc.queryForObject(
                    "SELECT updated_at FROM export_jobs WHERE id=?",
                    java.sql.Timestamp.class,
                    jobId)
                .toInstant());

    LegacyExportArtifactFacts decoded =
        LegacyExportArtifactFactsCodec.decode(
            new LegacyExportArtifactPayload(
                row.getPayloadJson().getBytes(StandardCharsets.UTF_8), row.getPayloadSha256()));
    assertThat(decoded).isEqualTo(draft.factsAt(row.getGeneratedAt()));
    assertThat(decoded.identity().exportJobId()).isEqualTo(jobId);
    assertThat(decoded.content().sha256()).isEqualTo(draft.contentSha256());
  }

  @Test
  void aDuplicateCompletionIsRejectedAndTheWinnerStaysIntact() {
    long jobId = runningJob("audit", "CSV");
    ExportJob winner =
        completion.complete(1L, jobId, draft(jobId, "audit", "CSV", "exports/1/winner.csv"), "winner");

    assertThatThrownBy(
            () ->
                completion.complete(
                    1L, jobId, draft(jobId, "audit", "CSV", "exports/1/loser.csv"), "loser"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("not running");

    ExportJob stored = job(jobId);
    assertThat(stored.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(stored.getObjectKey()).isEqualTo(winner.getObjectKey());
    assertThat(stored.getDownloadToken()).isEqualTo("winner");
    assertThat(factRows(jobId)).isEqualTo(1);
  }

  @Test
  void aFailureAfterTheFactsInsertRollsBackFactsLinkAndJobState() {
    long jobId = runningJob("audit", "CSV");
    LegacyExportArtifactDraft draft = draft(jobId, "audit", "CSV", "exports/1/rollback.csv");
    // The facts insert already happened; the guarded job update no longer matches a RUNNING row.
    doReturn(0)
        .when(sql)
        .markSucceeded(
            anyLong(), anyLong(), anyString(), anyInt(), anyString(), anyString(), anyLong(),
            anyLong());

    assertThatThrownBy(() -> completion.complete(1L, jobId, draft, "token"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("did not match");

    assertThat(factRows(jobId)).isZero();
    ExportJob stored = job(jobId);
    assertThat(stored.getStatus()).isEqualTo(ExportJob.RUNNING);
    assertThat(stored.getObjectKey()).isNull();
    assertThat(stored.getDownloadToken()).isNull();
    assertThat(stored.getArtifactFactsId()).isNull();
  }

  @Test
  void anIdentityMismatchIsRejectedBeforeAnyWrite() {
    long jobId = runningJob("audit", "CSV");
    long otherJobId = runningJob("audit", "CSV");
    LegacyExportArtifactDraft draft = draft(jobId, "audit", "CSV", "exports/1/" + jobId + ".csv");

    assertThatThrownBy(() -> completion.complete(1L, otherJobId, draft, "token"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("identity");
    assertThatThrownBy(() -> completion.complete(2L, jobId, draft, "token"))
        .as("a cross-tenant completion target is rejected before any database read")
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("identity");

    LegacyExportArtifactDraft wrongKey =
        draft(jobId, "audit", "CSV", "exports/1/" + jobId + "-x.csv");
    jdbc.update("UPDATE export_jobs SET query_key='players' WHERE id=?", jobId);
    assertThatThrownBy(() -> completion.complete(1L, jobId, wrongKey, "token"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("queryKey");

    assertThat(factRows(jobId)).isZero();
    assertThat(job(otherJobId).getStatus()).isEqualTo(ExportJob.RUNNING);
  }

  @Test
  void factsWithoutSuccessBlockAnotherCompletion() {
    long jobId = runningJob("audit", "CSV");
    jdbc.update(
        "INSERT INTO legacy_export_artifact_facts"
            + "(tenant_id,export_job_id,schema_version,payload_json,payload_sha256,generated_at)"
            + " VALUES(1,?,1,'{}',?,CURRENT_TIMESTAMP(6))",
        jobId,
        ExportProjectionPlan.sha256("{}".getBytes(StandardCharsets.UTF_8)));

    assertThatThrownBy(
            () ->
                completion.complete(
                    1L, jobId, draft(jobId, "audit", "CSV", "exports/1/second.csv"), "token"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("already exist");
    assertThat(job(jobId).getStatus()).isEqualTo(ExportJob.RUNNING);
    assertThat(factRows(jobId)).isEqualTo(1);
  }

  @Test
  void twoConcurrentCompletionsProduceExactlyOneWinner() throws Exception {
    long jobId = runningJob("audit", "CSV");
    LegacyExportArtifactDraft first = draft(jobId, "audit", "CSV", "exports/1/first.csv");
    LegacyExportArtifactDraft second = draft(jobId, "audit", "CSV", "exports/1/second.csv");
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger losses = new AtomicInteger();
    try {
      Future<?> one =
          pool.submit(
              () -> {
                start.await();
                try {
                  completion.complete(1L, jobId, first, "token-one");
                  wins.incrementAndGet();
                } catch (RuntimeException expected) {
                  losses.incrementAndGet();
                }
                return null;
              });
      Future<?> two =
          pool.submit(
              () -> {
                start.await();
                try {
                  completion.complete(1L, jobId, second, "token-two");
                  wins.incrementAndGet();
                } catch (RuntimeException expected) {
                  losses.incrementAndGet();
                }
                return null;
              });
      start.countDown();
      one.get(30, TimeUnit.SECONDS);
      two.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(wins.get()).as("exactly one completion commits").isEqualTo(1);
    assertThat(losses.get()).isEqualTo(1);
    assertThat(factRows(jobId)).isEqualTo(1);
    ExportJob stored = job(jobId);
    assertThat(stored.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(stored.getObjectKey()).isIn(first.identity().objectKey(), second.identity().objectKey());
    assertThat(stored.getDownloadToken()).isIn("token-one", "token-two");
  }

  private long runningJob(String queryKey, String format) {
    jdbc.update(
        "INSERT INTO export_jobs"
            + "(tenant_id,query_key,format,status,approval_state,row_count,download_count,created_at,updated_at)"
            + " VALUES(1,?,?,?, 'NOT_REQUIRED',0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
        queryKey,
        format,
        ExportJob.RUNNING);
    return jdbc.queryForObject(
        "SELECT MAX(id) FROM export_jobs WHERE tenant_id=1 AND query_key=?", Long.class, queryKey);
  }

  private LegacyExportArtifactDraft draft(
      long jobId, String queryKey, String format, String objectKey) {
    ExportJob job = new ExportJob();
    job.setId(jobId);
    job.setTenantId(1L);
    job.setQueryKey(queryKey);
    job.setFormat(format);
    return factory.capture(
        job,
        definition(queryKey),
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

  private ResolvedDefinition definition(String queryKey) {
    QueryDefinition entity = new QueryDefinition();
    entity.setId(5L);
    entity.setTenantId(1L);
    entity.setVersion(0L);
    entity.setQueryKey(queryKey);
    entity.setSourceKind("JPA");
    entity.setSourceRef("audit-logs");
    entity.setStatus("PUBLISHED");
    entity.setExportAllowed(true);
    entity.setDefinitionJson("{\"fields\":[\"action\"]}");
    return ResolvedDefinition.of(entity);
  }

  private ExportJob job(long jobId) {
    return jdbc.query(
            "SELECT * FROM export_jobs WHERE id=?",
            (rs, index) -> {
              ExportJob job = new ExportJob();
              job.setId(rs.getLong("id"));
              job.setStatus(rs.getString("status"));
              job.setObjectKey(rs.getString("object_key"));
              job.setWatermark(rs.getString("watermark"));
              job.setDownloadToken(rs.getString("download_token"));
              job.setRowCount(rs.getInt("row_count"));
              job.setArtifactFactsId(rs.getObject("artifact_facts_id", Long.class));
              java.sql.Timestamp expires = rs.getTimestamp("token_expires_at");
              job.setTokenExpiresAt(expires == null ? null : expires.toInstant());
              return job;
            },
            jobId)
        .stream()
        .findFirst()
        .orElseThrow();
  }

  private int factRows(long jobId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM legacy_export_artifact_facts WHERE export_job_id=?", Integer.class, jobId);
  }
}
