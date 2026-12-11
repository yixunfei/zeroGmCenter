package com.gmweb.service;

import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.repo.LegacyExportArtifactSql;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The sole transactional owner of "one successful legacy export artifact".
 *
 * <p>Called only after {@code objectStore.put} succeeded. In one Spring-managed transaction it locks
 * the tenant's job row, re-checks that the row is still the claimed RUNNING job with no prior
 * success, reads the database clock once, builds and encodes the schema-v1 facts, inserts them
 * under the {@code (tenant_id, export_job_id)} unique key, links the row and marks the job
 * SUCCEEDED with its object key, row count, watermark, download token and database-computed token
 * deadline.
 *
 * <p>Any failure rolls back the facts insert, the link and the job update together: there is no
 * second transaction that could complete the job without facts. The class is a separate bean so the
 * proxy applies; it is never invoked through a self-call from the worker.
 */
@Service
public class LegacyExportArtifactCompletionService {
  static final class CompletedReceipt extends LegacyApprovalWriteReceipt {
    private CompletedReceipt(long tenant, long child) { super(tenant, null, null, child,
        LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.SUCCEEDED); }
  }
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalCommitHooks commitHooks;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  private final LegacyExportArtifactSql sql;
  private final LegacyExportArtifactFactRepository facts;
  private final ExportJobRepository jobs;
  private final long downloadTtlSeconds;

  public LegacyExportArtifactCompletionService(
      LegacyExportArtifactSql sql,
      LegacyExportArtifactFactRepository facts,
      ExportJobRepository jobs,
      @Value("${app.platform.export.download-ttl-seconds:900}") long downloadTtlSeconds) {
    this.sql = sql;
    this.facts = facts;
    this.jobs = jobs;
    this.downloadTtlSeconds = downloadTtlSeconds;
  }

  @Transactional
  public ExportJob complete(
      long tenantId, long jobId, LegacyExportArtifactDraft draft, String downloadToken) {
    Objects.requireNonNull(draft, "draft is required");
    if (draft.identity().tenantId() != tenantId || draft.identity().exportJobId() != jobId)
      throw fail("captured identity does not match the completion target");
    if (downloadToken == null || downloadToken.isBlank())
      throw fail("download token is required");

    LegacyExportArtifactSql.LockedJob locked =
        sql.lockForCompletion(tenantId, jobId)
            .orElseThrow(() -> fail("export job is not available"));
    if (!ExportJob.RUNNING.equals(locked.status())) throw fail("export job is not running");
    if (!Objects.equals(locked.queryKey(), draft.identity().queryKey()))
      throw fail("queryKey does not match the captured job");
    if (!Objects.equals(locked.format(), draft.identity().format()))
      throw fail("format does not match the captured job");
    if (locked.objectKey() != null
        || locked.downloadToken() != null
        || locked.artifactFactsId() != null) throw fail("export job already has a completed artifact");
    if (facts.existsByTenantIdAndExportJobId(tenantId, jobId))
      throw fail("artifact facts already exist");

    Instant generatedAt = sql.currentTimestamp();
    LegacyExportArtifactFacts value = draft.factsAt(generatedAt);
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(value);

    LegacyExportArtifactFact row = new LegacyExportArtifactFact();
    row.setTenantId(tenantId);
    row.setExportJobId(jobId);
    row.setSchemaVersion(value.schemaVersion());
    row.setPayloadJson(new String(payload.copyPayload(), StandardCharsets.UTF_8));
    row.setPayloadSha256(payload.sha256());
    row.setGeneratedAt(generatedAt);
    facts.saveAndFlush(row);

    int updated =
        sql.markSucceeded(
            tenantId,
            jobId,
            draft.identity().objectKey(),
            draft.rowCount(),
            draft.identity().watermark(),
            downloadToken,
            downloadTtlSeconds,
            row.getId());
    if (updated != 1) throw fail("export job completion did not match a running row");

    commitHooks.register(LegacyApprovalHint.child(tenantId, jobId,
        LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.SUCCEEDED));
    sourceDispatcher.afterCommit(new CompletedReceipt(tenantId, jobId));
    return jobs.findByTenantIdAndId(tenantId, jobId)
        .orElseThrow(() -> fail("completed export job is not readable"));
  }

  private static LegacyExportArtifactFactsException fail(String reason) {
    return new LegacyExportArtifactFactsException(reason);
  }
}
