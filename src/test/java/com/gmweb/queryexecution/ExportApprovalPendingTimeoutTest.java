package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.ExportApprovalDecisionResult.Outcome;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 疑问：A5 是否只按 DB 时钟把到期待决行终态化为 CANCELLED+唯一审计，并与裁决/取消
 * 双序安全？最小用例：截止前裁决先提交→A5 零行；A5 先终态→裁决/取消 no-op（NOT_QUEUED）；
 * 已截止未扫→首次裁决仍不可；NULL TTL 永不超时。证据类型：真实 H2 短事务 + audit_logs
 * 唯一计数 + 决策链沿用（不重写裁决 API）。
 */
class ExportApprovalPendingTimeoutTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired ExportApprovalPendingTimeoutService pendingTimeouts;

  @Test void expiredPendingIsCancelledWithSingleAuditAndPendingAxisPreserved() {
    long id = pendingJob(Instant.now().minusSeconds(5));
    assertThat(pendingTimeouts.sweep()).isEqualTo(1);
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("CANCELLED");
    assertThat(row.get("failure")).isEqualTo("审批待决超时");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(row.get("approval_state")).isEqualTo("PENDING"); // 审批轴保留
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
    // 零预留/退款：执行用量账本无任何行
    assertThat(
            jdbc.queryForObject("select count(*) from dataset_export_usage", Long.class))
        .isZero();
    // 重入零行零事件
    assertThat(pendingTimeouts.sweep()).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
  }

  @Test void nullPendingTtlNeverTimesOut() {
    pendingJob(null);
    assertThat(pendingTimeouts.sweep()).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isZero();
  }

  @Test void unexpiredPendingStaysQueued() {
    long id = pendingJob(Instant.now().plusSeconds(3600));
    assertThat(pendingTimeouts.sweep()).isZero();
    assertThat(row(id).get("status")).isEqualTo("QUEUED");
  }

  @Test void decisionBeforeDeadlineWinsThenPendingTimeoutSeesZeroRows() {
    String approver = registerUser("ADMIN");
    long id = pendingJob(Instant.now().plusSeconds(3600));
    var decision = decideAs(approver, id, Verdict.APPROVE);
    assertThat(decision.outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(pendingTimeouts.sweep()).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isZero();
    assertThat(row(id).get("approval_state")).isEqualTo("APPROVED");
  }

  @Test void expiredPendingIsRejectedForFirstDecisionEvenBeforeSweep() {
    String approver = registerUser("ADMIN");
    long id = pendingJob(Instant.now().minusSeconds(5));
    var decision = decideAs(approver, id, Verdict.APPROVE);
    assertThat(decision.outcome()).isEqualTo(Outcome.PENDING_EXPIRED); // 已截止即使未扫也不得首次裁决
    assertThat(row(id).get("status")).isEqualTo("QUEUED"); // 裁决未改状态
    assertThat(pendingTimeouts.sweep()).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
  }

  @Test void timeoutBeforeDecisionConflictsAndTimeoutBeforeCancelIsFinal() {
    String approver = registerUser("ADMIN");
    long decidedId = pendingJob(Instant.now().minusSeconds(5));
    long cancelledId = pendingJob(Instant.now().minusSeconds(5));
    assertThat(pendingTimeouts.sweep()).isEqualTo(2);
    // 迟到裁决：行已 CANCELLED → NOT_QUEUED，不改状态不写裁决审计
    assertThat(decideAs(approver, decidedId, Verdict.APPROVE).outcome())
        .isEqualTo(Outcome.NOT_QUEUED);
    assertThat(decideAs(approver, decidedId, Verdict.REJECT).outcome())
        .isEqualTo(Outcome.NOT_QUEUED);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED")).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED")).isZero();
    // 迟到取消：终态 no-op
    store.cancel(cancelledId, 1L, OWNER);
    var row = row(cancelledId);
    assertThat(row.get("status")).isEqualTo("CANCELLED");
    assertThat(row.get("failure")).isEqualTo("审批待决超时");
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(2);
  }

  @Autowired DatasetJobStore store;
}
