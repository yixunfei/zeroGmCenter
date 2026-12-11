package com.gmweb.routing;

import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Restricted-summary audit of the multi-target plan lifecycle (design §4).
 *
 * <p>Allowed content is exactly: plan id, target count, failed ordinal, stable code and scanned row count. Physical
 * namespace/object, enforced filter values, field values, SQL text and credentials must never appear here.</p>
 */
@Component
public class MultiTargetAudit {
  static final String ACTION_REJECTED = "MULTI_TARGET_REJECTED";
  static final String ACTION_STARTED = "MULTI_TARGET_STARTED";
  static final String ACTION_FAILED = "MULTI_TARGET_FAILED";
  static final String ACTION_CANCELLED = "MULTI_TARGET_CANCELLED";
  static final String ACTION_COMPLETED = "MULTI_TARGET_COMPLETED";
  /**
   * Restricted success terminal of the single-shot execution preview (R2 local contract supplement). It means "this
   * bounded preview finished", never "every source was exhausted": R6 E14 keeps {@link #ACTION_COMPLETED} as the only
   * completion action and that one stays reserved for a proven complete read.
   */
  static final String ACTION_PREVIEW_FINISHED = "MULTI_TARGET_PREVIEW_FINISHED";
  /**
   * H05-MULTI-TARGET-READ-CONTINUATION (R1): one successfully delivered continuable page whose plan stays live.
   * Exactly one such record per delivered page; a terminal page writes no page record, only its single terminal.
   */
  static final String ACTION_PREVIEW_PAGE = "MULTI_TARGET_PREVIEW_PAGE";

  private final AuditService audit;

  public MultiTargetAudit(AuditService audit) { this.audit = audit; }

  public static String newPlanId() { return "mtp-" + UUID.randomUUID(); }

  /**
   * Zero-external-call rejection (E1-E3): exactly one record and no STARTED, because no connection was ever opened.
   * The record is keyed by dataset id, mirroring the dataset audit convention.
   */
  public void rejected(MultiTargetRejection rejection, long datasetId) {
    audit.record(actor(), ACTION_REJECTED, String.valueOf(datasetId),
        summary(rejection.planId(), rejection.targetCount(), rejection.failedOrdinal(), rejection.code(), 0));
  }

  /**
   * Describe-stage hook: written once before the first external {@code fields} call. Plan building itself performs no
   * external call, so this slice does not trigger it (design §2.1 state table: a built plan is {@code PLANNED}).
   */
  public void started(String planId, long datasetId, int targetCount) {
    audit.record(actor(), ACTION_STARTED, String.valueOf(datasetId),
        summary(planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL, "STARTED", 0));
  }

  /**
   * The single plan-level terminal record written after describe closes its metadata resources. {@code code} is the
   * stable code. The five plan-level call counters (design §2.1/§4) are cumulative facts: {@code fields} is the
   * number of {@code Session.fields} calls that actually happened and is never rewritten to zero because a later
   * target failed; uniqueness queries, cursor lease attempts, dispatches and row queries are structurally zero for
   * the describe slice, which never opens a cursor.
   */
  public void terminal(String action, String planId, long datasetId, int targetCount, int failedOrdinal,
      String code, int fieldsCalls) {
    audit.record(actor(), action, String.valueOf(datasetId),
        summary(planId, targetCount, failedOrdinal, code, 0) + ",fields=" + fieldsCalls
            + ",uniqueness=0,leaseAttempts=0,dispatches=0,rowQueries=0");
  }

  /**
   * Execution terminal record (H05-MULTI-TARGET-READ-EXECUTION R2, extended by H05-MULTI-TARGET-READ-ORDERED R1):
   * same restricted summary, but the call counters are the real cumulative facts of the execution slice.
   * {@code fields} is the number of {@code Session.fields} calls, {@code uniqueness} the read-only uniqueness
   * evidence queries (ORDERED only, zero for an unordered plan), {@code leaseAttempts} the cursor lease attempts (a
   * failed attempt counts), {@code dispatches} the row queries actually dispatched to the source, {@code rowQueries}
   * the verified row queries that reached the row phase, and {@code scannedRows} the rows really fetched including
   * probe rows.
   */
  void terminal(String action, String planId, long datasetId, int targetCount, int failedOrdinal, String code,
      int fieldsCalls, int uniqueness, int leaseAttempts, int dispatches, int rowQueries, int scannedRows) {
    audit.record(actor(), action, String.valueOf(datasetId),
        summary(planId, targetCount, failedOrdinal, code, scannedRows) + ",fields=" + fieldsCalls
            + ",uniqueness=" + uniqueness + ",leaseAttempts=" + leaseAttempts + ",dispatches=" + dispatches
            + ",rowQueries=" + rowQueries);
  }

  /**
   * Accepted UNORDERED execution shape: no uniqueness evidence query is ever issued, so the ten-argument counter
   * form and the twelve-argument form describe the same fact.
   */
  void terminal(String action, String planId, long datasetId, int targetCount, int failedOrdinal, String code,
      int fieldsCalls, int leaseAttempts, int dispatches, int rowQueries, int scannedRows) {
    terminal(action, planId, datasetId, targetCount, failedOrdinal, code, fieldsCalls, 0, leaseAttempts, dispatches,
        rowQueries, scannedRows);
  }

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION (R1): the page-level record of one delivered continuable page. The summary
   * carries the planId, the sequence position and the delivered row count with the fixed {@code PAGE_DELIVERED}
   * code; it is written after the page was consumed and may throw the audit store's own runtime exception, which
   * then propagates raw: the page stays delivered, the plan stays live and no second record is written.
   */
  void page(String planId, long datasetId, int page, int deliveredRows) {
    audit.record(actor(), ACTION_PREVIEW_PAGE, String.valueOf(datasetId),
        summary(planId, 0, MultiTargetRejection.NO_TARGET_ORDINAL, "PAGE_DELIVERED", 0)
            + ",page=" + page + ",rows=" + deliveredRows);
  }

  private static String summary(String planId, int targetCount, int failedOrdinal, String code, int scannedRows) {
    return "planId=" + planId + ",targetCount=" + targetCount + ",failedOrdinal=" + failedOrdinal
        + ",code=" + code + ",scannedRows=" + scannedRows;
  }

  private static String actor() {
    String actor = TenantContext.actor();
    return actor == null ? "system" : actor;
  }
}
