package com.gmweb.service;

import static com.gmweb.service.LegacyExportDownloadPolicyException.Reason.DOWNLOAD_REVALIDATION_DENIED;

import com.gmweb.model.ExportJob;
import com.gmweb.repo.LegacyExportDownloadPreparationStore;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportArtifactFacts.ArtifactScope;
import com.gmweb.service.LegacyExportDownloadFactsService.JobBinding;
import com.gmweb.service.LegacyExportDownloadFactsService.VerifiedFacts;
import java.time.Instant;
import java.util.Objects;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** P only: each invocation re-reads current state. No objects, receipts, metrics or audit writes. */
@Service
public class LegacyExportDownloadPreparationService {
  private final LegacyExportDownloadPreparationStore store;
  private final LegacyExportDownloadFactsService facts;
  private final LegacyExportDownloadPolicyService policy;
  private final LegacyExportDownloadSubjectService subject;

  public LegacyExportDownloadPreparationService(LegacyExportDownloadPreparationStore store,
      LegacyExportDownloadFactsService facts, LegacyExportDownloadPolicyService policy,
      LegacyExportDownloadSubjectService subject) {
    this.store = store;
    this.facts = facts;
    this.policy = policy;
    this.subject = subject;
  }

  /** Future R must run after this proxy returns, when P has committed and released its lock. */
  @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
      noRollbackFor = TokenExpired.class)
  public PreparedDownload prepare(long tenantId, LegacyExportDownloadLocator locator) {
    String caller = requireCaller(tenantId);
    if (locator == null) throw new IllegalArgumentException("Invalid download locator");
    ExportJob job = store.lockCurrent(tenantId, locator)
        .orElseThrow(() -> new IllegalArgumentException("Download not found"));
    if (!ExportJob.SUCCEEDED.equals(job.getStatus())) throw new NotReady();
    Instant now = Instant.now();
    if (tokenExpired(job.getTokenExpiresAt(), now)) {
      store.expire(tenantId, job.getId(), now);
      throw new TokenExpired();
    }
    VerifiedFacts verified = facts.read(tenantId, JobBinding.from(job));
    policy.review(tenantId, verified);
    subject.review(tenantId, verified);
    return new PreparedDownload(job, caller, verified);
  }

  static boolean tokenExpired(Instant deadline, Instant now) {
    return deadline == null || !now.isBefore(deadline);
  }

  static String requireCaller(long tenantId) {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (tenantId <= 0 || !Objects.equals(TenantContext.get(), tenantId)
        || authentication == null || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken
        || authentication.getName() == null || authentication.getName().isBlank()
        || (authentication.getDetails() instanceof Number number && number.longValue() != tenantId))
      throw new LegacyExportDownloadPolicyException(DOWNLOAD_REVALIDATION_DENIED);
    return authentication.getName();
  }

  public static final class NotReady extends IllegalStateException {
    private NotReady() { super("Download is not ready"); }
  }

  /** The sole commit-on-rejection exception, minted only after the expiry update succeeds. */
  public static final class TokenExpired extends IllegalStateException {
    private TokenExpired() { super("Download token expired"); }
  }

  /** Immutable P evidence, not a successful-download receipt. Only this owner can construct it. */
  public static final class PreparedDownload {
    private final long tenantId;
    private final long jobId;
    private final String caller;
    private final String queryKey;
    private final String requestedBy;
    private final String format;
    private final String objectKey;
    private final String watermark;
    private final long factsId;
    private final String payloadSha256;
    private final ArtifactScope artifactScope;
    private final Instant tokenExpiresAt;
    private final String contentType;
    private final long contentLength;
    private final String contentSha256;

    private PreparedDownload(ExportJob job, String caller, VerifiedFacts verified) {
      tenantId = job.getTenantId();
      jobId = job.getId();
      this.caller = caller;
      queryKey = job.getQueryKey();
      requestedBy = job.getRequestedBy();
      format = job.getFormat();
      objectKey = job.getObjectKey();
      watermark = job.getWatermark();
      factsId = verified.factsId();
      payloadSha256 = verified.payloadSha256();
      artifactScope = verified.facts().scope();
      tokenExpiresAt = job.getTokenExpiresAt();
      contentType = verified.facts().content().contentType();
      contentLength = verified.facts().content().length();
      contentSha256 = verified.facts().content().sha256();
    }

    public long tenantId() { return tenantId; }
    public long jobId() { return jobId; }
    public String caller() { return caller; }
    public String queryKey() { return queryKey; }
    public String requestedBy() { return requestedBy; }
    public String format() { return format; }
    public String objectKey() { return objectKey; }
    public String watermark() { return watermark; }
    public long factsId() { return factsId; }
    public String payloadSha256() { return payloadSha256; }
    public ArtifactScope artifactScope() { return artifactScope; }
    public Instant tokenExpiresAt() { return tokenExpiresAt; }
    public String contentType() { return contentType; }
    public long contentLength() { return contentLength; }
    public String contentSha256() { return contentSha256; }
    @Override public String toString() { return "PreparedDownload[redacted]"; }
  }
}

