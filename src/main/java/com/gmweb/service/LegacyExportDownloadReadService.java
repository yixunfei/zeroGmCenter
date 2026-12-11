package com.gmweb.service;

import com.gmweb.platform.ObjectStore;
import com.gmweb.service.LegacyExportDownloadPreparationService.PreparedDownload;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Sole P/R/C coordinator. Invoke through the Spring proxy, including from transactional callers. */
@Service
public class LegacyExportDownloadReadService {
  private final LegacyExportDownloadPreparationService preparation;
  private final ObjectStore objects;
  private final LegacyExportDownloadReceiptService receipt;

  public LegacyExportDownloadReadService(LegacyExportDownloadPreparationService preparation,
      ObjectStore objects, LegacyExportDownloadReceiptService receipt) {
    this.preparation = preparation;
    this.objects = objects;
    this.receipt = receipt;
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Content read(long tenantId, LegacyExportDownloadLocator locator) {
    PreparedDownload prepared = prepare(tenantId, locator);
    // Object-store failures keep their existing mapping; only P/C boundary failures are classified.
    byte[] loaded = objects.read(prepared.objectKey());
    if (loaded == null) throw invalid();
    // Take ownership before validation; neither the store nor a later caller can mutate our bytes.
    byte[] verified = loaded.clone();
    if (verified.length != prepared.contentLength()
        || !sha256(verified).equals(prepared.contentSha256())) throw invalid();
    record(prepared); // Proxy return includes commit. Never expose bytes before this succeeds.
    return new Content(prepared, verified);
  }

  /**
   * P rejects with its own typed reasons, and an unknown locator stays a plain
   * {@link IllegalArgumentException} (400 at the HTTP boundary). Anything else is a store/database
   * failure and must not be reported as a business refusal.
   */
  private PreparedDownload prepare(long tenantId, LegacyExportDownloadLocator locator) {
    try {
      return preparation.prepare(tenantId, locator);
    } catch (LegacyExportDownloadPolicyException business) {
      throw business;
    } catch (LegacyExportDownloadFactsException business) {
      throw business;
    } catch (LegacyExportDownloadPreparationService.NotReady business) {
      throw business;
    } catch (LegacyExportDownloadPreparationService.TokenExpired business) {
      throw business;
    } catch (IllegalArgumentException locatorRejected) {
      throw locatorRejected;
    } catch (RuntimeException infrastructure) {
      throw new LegacyExportDownloadInfrastructureException(infrastructure);
    }
  }

  /** C's business refusals propagate; an audit/database failure is infrastructure, never a denial. */
  private void record(PreparedDownload prepared) {
    try {
      receipt.record(prepared);
    } catch (LegacyExportDownloadReceiptService.Changed changed) {
      throw changed;
    } catch (LegacyExportDownloadReceiptService.TokenExpired expired) {
      throw expired;
    } catch (LegacyExportDownloadFactsException factsRejected) {
      throw factsRejected;
    } catch (RuntimeException infrastructure) {
      throw new LegacyExportDownloadInfrastructureException(infrastructure);
    }
  }

  private static LegacyExportDownloadFactsException invalid() {
    return new LegacyExportDownloadFactsException(
        LegacyExportDownloadFactsException.Reason.DOWNLOAD_FACTS_INVALID);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  /** Owns the verified array exclusively; access always copies. No entity, caller, token or facts. */
  public static final class Content {
    private final long jobId;
    private final String format;
    private final String objectKey;
    private final String watermark;
    private final String contentType;
    private final String contentSha256;
    private final byte[] bytes;

    private Content(PreparedDownload prepared, byte[] ownedBytes) {
      jobId = prepared.jobId();
      format = prepared.format();
      objectKey = prepared.objectKey();
      watermark = prepared.watermark();
      contentType = prepared.contentType();
      contentSha256 = prepared.contentSha256();
      bytes = ownedBytes;
    }

    public long jobId() { return jobId; }
    public String format() { return format; }
    public String objectKey() { return objectKey; }
    public String watermark() { return watermark; }
    public String contentType() { return contentType; }
    public long contentLength() { return bytes.length; }
    public String contentSha256() { return contentSha256; }
    public byte[] copyBytes() { return bytes.clone(); }
    @Override public String toString() { return "DownloadContent[redacted]"; }
  }
}
