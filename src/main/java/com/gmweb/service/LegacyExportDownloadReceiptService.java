package com.gmweb.service;

import com.gmweb.model.ExportJob;
import com.gmweb.repo.LegacyExportDownloadPreparationStore;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadPreparationService.PreparedDownload;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** C only. Future R must verify the whole object outside a transaction before calling this proxy. */
@Service
public class LegacyExportDownloadReceiptService {
  private final LegacyExportDownloadPreparationStore store;
  private final LegacyExportDownloadFactsService facts;
  private final AuditService audit;

  public LegacyExportDownloadReceiptService(LegacyExportDownloadPreparationStore store,
      LegacyExportDownloadFactsService facts, AuditService audit) {
    this.store = store;
    this.facts = facts;
    this.audit = audit;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
      noRollbackFor = TokenExpired.class)
  public Receipt record(PreparedDownload prepared) {
    if (prepared == null) throw new IllegalArgumentException("Preparation required");
    String caller = LegacyExportDownloadPreparationService.requireCaller(prepared.tenantId());
    if (!Objects.equals(caller, prepared.caller())) throw new Changed();
    ExportJob job = store.lockCurrent(prepared.tenantId(),
        new LegacyExportDownloadLocator.ById(prepared.jobId())).orElseThrow(Changed::new);
    if (!ExportJob.SUCCEEDED.equals(job.getStatus())) throw new Changed();
    Instant now = currentTime();
    if (LegacyExportDownloadPreparationService.tokenExpired(job.getTokenExpiresAt(), now)) {
      store.expire(prepared.tenantId(), prepared.jobId(), now);
      throw new TokenExpired();
    }
    if (!Objects.equals(job.getObjectKey(), prepared.objectKey())
        || !Objects.equals(job.getArtifactFactsId(), prepared.factsId())) throw new Changed();
    var current = facts.read(prepared.tenantId(), LegacyExportDownloadFactsService.JobBinding.from(job));
    if (current.factsId() != prepared.factsId()
        || !Objects.equals(current.payloadSha256(), prepared.payloadSha256())) throw new Changed();
    int count = store.incrementDownloadCount(prepared.tenantId(), prepared.jobId());
    var scope = prepared.artifactScope().scope();
    String trace = TenantContext.traceId();
    try (var ignored = new BackgroundExecutionContext(prepared.tenantId(), scope.gameId(),
        scope.environmentId(), caller)) {
      TenantContext.setZone(scope.zoneId());
      TenantContext.setTrace(trace);
      // requestedBy is bounded independently so detail remains below the persisted 2000-char budget.
      String requester = prepared.requestedBy() == null ? "" : prepared.requestedBy();
      requester = requester.substring(0, Math.min(256, requester.length())).replaceAll("[\\p{Cntrl}]", " ");
      audit.record(caller, "EXPORT_DOWNLOADED", Long.toString(prepared.jobId()),
          "job=" + prepared.jobId() + ";requestedBy=" + requester + ";result=SUCCESS;count=" + count);
    }
    return new Receipt(prepared.jobId(), count);
  }

  Instant currentTime() { return Instant.now(); }

  public record Receipt(long jobId, int downloadCount) {}
  public static final class Changed extends IllegalStateException {
    private Changed() { super("Download preparation changed"); }
  }
  public static final class TokenExpired extends IllegalStateException {
    private TokenExpired() { super("Download token expired"); }
  }
}
