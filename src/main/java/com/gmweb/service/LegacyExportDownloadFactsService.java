package com.gmweb.service;

import static com.gmweb.service.LegacyExportDownloadFactsException.Reason.DOWNLOAD_FACTS_INVALID;
import static com.gmweb.service.LegacyExportDownloadFactsException.Reason.DOWNLOAD_FACTS_REQUIRED;

import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reads and binds stored facts only; authorization, token checks and object reads belong to P/R/C. */
@Service
public class LegacyExportDownloadFactsService {
  private final LegacyExportArtifactFactRepository repository;

  public LegacyExportDownloadFactsService(LegacyExportArtifactFactRepository repository) {
    this.repository = repository;
  }

  /** Joins the caller's transaction; this does not promise a cross-table instantaneous snapshot. */
  @Transactional(readOnly = true)
  public VerifiedFacts read(long tenantId, JobBinding job) {
    if (tenantId <= 0 || job == null || job.tenantId() == null || job.tenantId() != tenantId
        || job.jobId() == null || job.jobId() <= 0
        || (job.artifactFactsId() != null && job.artifactFactsId() <= 0)) throw invalid();

    // Infrastructure exceptions deliberately escape without conversion to a facts rejection.
    LegacyExportArtifactFact row =
        repository.findByTenantIdAndExportJobId(tenantId, job.jobId()).orElse(null);
    if (row == null) {
      if (job.artifactFactsId() == null)
        throw new LegacyExportDownloadFactsException(DOWNLOAD_FACTS_REQUIRED);
      throw invalid();
    }
    if (job.artifactFactsId() == null || !job.artifactFactsId().equals(row.getId())
        || !Objects.equals(row.getTenantId(), tenantId)
        || !Objects.equals(row.getExportJobId(), job.jobId())) throw invalid();

    String digest = row.getPayloadSha256();
    LegacyExportArtifactFacts facts;
    try {
      facts = LegacyExportArtifactFactsCodec.decode(utf8(row.getPayloadJson()), digest);
    } catch (LegacyExportArtifactFactsException corrupt) {
      // Do not carry input values or codec exception text into the public rejection.
      throw invalid();
    }
    LegacyExportArtifactFacts.Identity identity = facts.identity();
    if (row.getSchemaVersion() != facts.schemaVersion()
        || !Objects.equals(row.getGeneratedAt(), facts.generation().generatedAt())
        || identity.tenantId() != tenantId || identity.exportJobId() != job.jobId()
        || !Objects.equals(identity.queryKey(), job.queryKey())
        || !Objects.equals(identity.format(), job.format())
        || !Objects.equals(identity.objectKey(), job.objectKey())
        || !Objects.equals(identity.watermark(), job.watermark())) throw invalid();
    return new VerifiedFacts(row.getId(), digest, facts);
  }

  private static byte[] utf8(String text) {
    int limit = LegacyExportArtifactFactsCodec.MAX_PAYLOAD_BYTES;
    if (text == null || text.isEmpty() || text.length() > limit) throw invalid();
    int bytes = 0;
    for (int i = 0; i < text.length(); i++) {
      char value = text.charAt(i);
      if (value < 0x80) bytes++;
      else if (value < 0x800) bytes += 2;
      else if (Character.isHighSurrogate(value)) {
        if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw invalid();
        bytes += 4;
      } else {
        if (Character.isLowSurrogate(value)) throw invalid();
        bytes += 3;
      }
      if (bytes > limit) throw invalid();
    }
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static LegacyExportDownloadFactsException invalid() {
    return new LegacyExportDownloadFactsException(DOWNLOAD_FACTS_INVALID);
  }

  /** Scalar copy of an already located job; no entity, token or request context is retained. */
  public record JobBinding(
      Long tenantId, Long jobId, Long artifactFactsId, String queryKey, String format,
      String objectKey, String watermark) {
    public static JobBinding from(ExportJob job) {
      if (job == null) throw invalid();
      return new JobBinding(job.getTenantId(), job.getId(), job.getArtifactFactsId(),
          job.getQueryKey(), job.getFormat(), job.getObjectKey(), job.getWatermark());
    }

    @Override
    public String toString() {
      return "JobBinding[redacted]";
    }
  }

  /** Only this owner can mint a verified result; all retained components are immutable. */
  public static final class VerifiedFacts {
    private final long factsId;
    private final String payloadSha256;
    private final LegacyExportArtifactFacts facts;

    private VerifiedFacts(long factsId, String payloadSha256, LegacyExportArtifactFacts facts) {
      this.factsId = factsId;
      this.payloadSha256 = payloadSha256;
      this.facts = facts;
    }

    public long factsId() { return factsId; }
    public String payloadSha256() { return payloadSha256; }
    public LegacyExportArtifactFacts facts() { return facts; }

    @Override
    public String toString() { return "VerifiedFacts[redacted]"; }
  }
}
