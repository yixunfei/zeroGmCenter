package com.gmweb.routing;

import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Restricted-summary audit of the bounded-join lifecycle (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1 and
 * H06-BOUNDED-JOIN-EXECUTION R1, design R3 §5.3).
 *
 * <p>The planning slice performs zero external data-source calls, so it writes exactly one record kind: the single
 * {@code JOIN_REJECTED} of a refused plan, and deliberately no lifecycle writer. The execution slice owns the rest of the
 * lifecycle: exactly one {@code JOIN_STARTED} before its first external call and exactly one terminal record per attempt
 * - {@code JOIN_COMPLETED}, {@code JOIN_FAILED}, {@code JOIN_CANCELLED} or {@code JOIN_REJECTED}. There is no
 * restricted-success action and no partial terminal: {@code COMPLETED} is the only success action, and a failed or
 * cancelled attempt publishes no row at all.</p>
 *
 * <p>Allowed content is exactly: join id, both caller-stated {@code questionId=version} pairs, the failed side, the
 * stable code and the cumulative call/row counters. Physical namespace/object, enforced filter values, key or row
 * values, SQL text and credentials must never appear. The audit record is keyed by the join id, not by a dataset id: a
 * join spans two datasets, so there is no single dataset target that would not imply the other side.</p>
 *
 * <p>An audit store failure propagates unchanged and no second terminal record is written (design R3 §5.3).</p>
 */
@Component
public class JoinAudit {
  static final String ACTION_REJECTED = "JOIN_REJECTED";
  /** The single lifecycle record written before the execution stage's first external call. */
  static final String ACTION_STARTED = "JOIN_STARTED";
  static final String ACTION_FAILED = "JOIN_FAILED";
  static final String ACTION_CANCELLED = "JOIN_CANCELLED";
  /** The only success terminal action of this slice; it means both inputs were proven complete. */
  static final String ACTION_COMPLETED = "JOIN_COMPLETED";

  private final AuditService audit;

  public JoinAudit(AuditService audit) { this.audit = audit; }

  /** Correlation id of one join attempt; the same prefix the future response would carry (design §1.4). */
  public static String newJoinId() { return "mjoin-" + UUID.randomUUID(); }

  /**
   * Exactly one record per refused plan, and never a lifecycle record: planning opens no connection, calls no
   * {@code fields}, takes no lease, opens no cursor and dispatches no row query, so the counters are written as the
   * real {@code 0} rather than omitted.
   */
  public void rejected(JoinRejection rejection, JoinContract.JoinRequest request) {
    audit.record(actor(), ACTION_REJECTED, rejection.joinId(),
        summary(rejection, leftRef(request), rightRef(request)));
  }

  /**
   * The single lifecycle record of one execution attempt, written before its first external call. The inherited
   * describe counters are the real ones the previous stage spent; this stage's own lease, dispatch and row-query
   * counters are still their real {@code 0} at this point and are never pre-filled.
   */
  public void started(JoinExecuteFailure.Facts facts) {
    audit.record(actor(), ACTION_STARTED, facts.joinId(), startedSummary(facts));
  }
  /**
   * The single terminal record of one execution attempt, written after every taken resource is closed and the terminal
   * dependency review passed. {@code facts} are the cumulative real counters: the inherited describe calls, this
   * stage's lease, dispatch and row-query counts, both scan counters and both output counters. A side that was scanned
   * before the failure keeps its scan count; a side that never ran keeps its real {@code 0}.
   */
  public void terminal(String action, JoinExecuteFailure.Facts facts, String failedSide, String code) {
    audit.record(actor(), action, facts.joinId(), terminalSummary(facts, failedSide, code));
  }

  private static String summary(JoinRejection rejection, JoinInputRef left, JoinInputRef right) {
    return "joinId=" + rejection.joinId()
        + ",left=" + question(left)
        + ",right=" + question(right)
        + ",failedSide=" + rejection.failedSideText()
        + ",code=" + rejection.code()
        + ",buildRows=0,probeRows=0,outputRows=0,outputBytes=0"
        + ",fields=0,leaseAttempts=0,dispatches=0,rowQueries=0";
  }

  private static String startedSummary(JoinExecuteFailure.Facts facts) {
    return "joinId=" + facts.joinId()
        + ",left=" + facts.leftQuestion() + "=" + facts.leftVersion()
        + ",right=" + facts.rightQuestion() + "=" + facts.rightVersion()
        + ",failedSide=" + JoinRejection.NO_SIDE
        + ",code=STARTED"
        + ",buildRows=" + facts.scannedBuildRows()
        + ",probeRows=" + facts.scannedProbeRows()
        + ",outputRows=" + facts.outputRows()
        + ",outputBytes=" + facts.outputBytes()
        + ",fields=" + facts.fieldsCalls()
        + ",leaseAttempts=" + facts.leaseAttempts()
        + ",dispatches=" + facts.dispatches()
        + ",rowQueries=" + facts.rowQueries();
  }

  private static String terminalSummary(JoinExecuteFailure.Facts facts, String failedSide, String code) {
    return "joinId=" + facts.joinId()
        + ",left=" + facts.leftQuestion() + "=" + facts.leftVersion()
        + ",right=" + facts.rightQuestion() + "=" + facts.rightVersion()
        + ",failedSide=" + failedSide
        + ",code=" + code
        + ",buildRows=" + facts.scannedBuildRows()
        + ",probeRows=" + facts.scannedProbeRows()
        + ",outputRows=" + facts.outputRows()
        + ",outputBytes=" + facts.outputBytes()
        + ",fields=" + facts.fieldsCalls()
        + ",leaseAttempts=" + facts.leaseAttempts()
        + ",dispatches=" + facts.dispatches()
        + ",rowQueries=" + facts.rowQueries();
  }

  /** The caller's own request facts only: never a name, a definition, a physical target or an existence claim. */
  private static String question(JoinInputRef reference) {
    if (reference == null || reference.questionId() == null || reference.questionVersion() == null) return "none";
    return reference.questionId() + "=" + reference.questionVersion();
  }

  private static JoinInputRef leftRef(JoinContract.JoinRequest request) { return request == null ? null : request.left(); }

  private static JoinInputRef rightRef(JoinContract.JoinRequest request) { return request == null ? null : request.right(); }

  private static String actor() {
    String actor = TenantContext.actor();
    return actor == null ? "system" : actor;
  }
}
