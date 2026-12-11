package com.gmweb.web;

import com.gmweb.service.ExportJobService;
import com.gmweb.service.LegacyExportDownloadFactsException;
import com.gmweb.service.LegacyExportDownloadInfrastructureException;
import com.gmweb.service.LegacyExportDownloadPolicyException;
import com.gmweb.service.LegacyExportDownloadReadService.Content;
import com.gmweb.service.LegacyExportDownloadReceiptService;
import com.gmweb.service.LegacyExportDownloadPreparationService;
import com.gmweb.service.MetricsService;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The only HTTP-facing adapter for the two legacy download entrypoints.
 *
 * <p>It owns no authorization, transaction or persistence: both methods call one
 * {@link ExportJobService} facade that delegates to the single P/R/C owner. Its job is to record
 * exactly one metric per request (success after C returned, or one fixed low-cardinality rejection
 * category) and to let the typed failures reach the local advice. Metrics never contain a token,
 * job id, object key, field name or caller.
 */
@Component
public class LegacyExportDownloadHttpAdapter {
  private static final Logger log = LoggerFactory.getLogger(LegacyExportDownloadHttpAdapter.class);

  private final ExportJobService exports;
  private final MetricsService metrics;

  public LegacyExportDownloadHttpAdapter(ExportJobService exports, MetricsService metrics) {
    this.exports = exports;
    this.metrics = metrics;
  }

  /** Id locator path. Response metadata is taken from the same reviewed result. */
  public Content downloadById(long id) {
    return execute(() -> exports.content(id));
  }

  /** Token locator path. The token only locates a row; P re-checks caller and tenant. */
  public Content downloadByToken(String token) {
    return execute(() -> exports.download(token));
  }

  private Content execute(Supplier<Content> call) {
    try {
      Content content = call.get();
      recordSuccess();
      return content;
    } catch (LegacyExportDownloadPolicyException failure) {
      rejected(failure.reason().name());
      throw failure;
    } catch (LegacyExportDownloadFactsException failure) {
      rejected(failure.reason().name());
      throw failure;
    } catch (LegacyExportDownloadPreparationService.NotReady failure) {
      rejected(Rejection.INVALID_STATE);
      throw failure;
    } catch (LegacyExportDownloadPreparationService.TokenExpired failure) {
      rejected(Rejection.INVALID_STATE);
      throw failure;
    } catch (LegacyExportDownloadReceiptService.Changed failure) {
      rejected(Rejection.INVALID_STATE);
      throw failure;
    } catch (LegacyExportDownloadReceiptService.TokenExpired failure) {
      rejected(Rejection.INVALID_STATE);
      throw failure;
    } catch (LegacyExportDownloadInfrastructureException failure) {
      rejected(Rejection.INTERNAL_ERROR);
      throw failure;
    } catch (IllegalArgumentException failure) {
      // Unknown/cross-tenant locator (and object-not-found) keep the existing 400 mapping.
      rejected(Rejection.VALIDATION_ERROR);
      throw failure;
    } catch (RuntimeException failure) {
      // Object-store failures keep their historical HTTP mapping; the metric still says infra.
      rejected(Rejection.INTERNAL_ERROR);
      throw failure;
    }
  }

  private void recordSuccess() {
    try {
      metrics.recordExportDownload();
    } catch (RuntimeException failure) {
      log.warn("Could not record legacy export download metric", failure);
    }
  }

  private void rejected(Rejection reason) {
    rejected(reason.name());
  }

  private void rejected(String reason) {
    try {
      metrics.recordExportDownloadRejected(reason);
    } catch (RuntimeException failure) {
      log.warn("Could not record legacy export download rejection metric", failure);
    }
  }

  /** Fixed categories only; never derived from a token, id, field, object key or user value. */
  private enum Rejection {
    DOWNLOAD_REVALIDATION_DENIED,
    DOWNLOAD_FACTS_REQUIRED,
    DOWNLOAD_FACTS_INVALID,
    DOWNLOAD_REGENERATION_REQUIRED,
    DOWNLOAD_DEFINITION_INVALID,
    INVALID_STATE,
    VALIDATION_ERROR,
    INTERNAL_ERROR
  }
}
