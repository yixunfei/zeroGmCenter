package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.approval.ApprovalState;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 疑问：A6 是否按 ①→③→② 优先级把失效审批行终态化，重入/与 A4、cancel 双序均唯一？
 * 最小用例：三分支各自 failure+审计；多原因优先级（①>②，事实缺失>规则变化）；健康
 * NOT_REQUIRED 不动；A4 先/A6 先双序唯一 EXPIRED；cancel 先/A6 先；重入零行零事件。
 * 证据类型：真实 H2 逐行短事务 + audit_logs 唯一计数与 detail 断言。
 * （审计故障回滚与 201 行轮转在 ExportApprovalCleanupAuditFailureTest。）
 */
class ExportApprovalStaleCleanupTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired ExportApprovalStaleCleanupService staleCleanups;
  @Autowired DatasetJobStore store;
  @Autowired DatasetJobApprovalSql approvalSql;

  /**
   * H20-CLAIM-CLEANUP-SCAN-STATUS-01（R2）：扫描集合断言（非 sweep 计数，防"返回 0 掩盖
   * 无效扫描"）。历史终态（迁移 NOT_REQUIRED+NULL 事实）与 RUNNING（归恢复分支）不得占
   * 名额；三分支 QUEUED 仍扫到；成功处理后不再入集合。
   */
  @Test void staleScanExcludesNonQueuedRowsAndKeepsThreeQueuedBranches() {
    // 历史终态标记：FAILED + NOT_REQUIRED + NULL 事实/规则（命中①谓词的合法历史行）
    long historical =
        frozenJob(ApprovalState.NOT_REQUIRED, null, null, null, null);
    jdbc.update(
        "update dataset_execution_jobs set status='FAILED', failure='历史行' where id=?",
        historical);
    // RUNNING + APPROVED 已过期（命中②谓词；RUNNING 归租约恢复分支，不经 A6）
    long running =
        frozenJob(
            ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='lease-old',"
            + " lease_until=? where id=?",
        Timestamp.from(Instant.now().minusSeconds(5)),
        running);
    long rulesChanged =
        frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    long nullValidity = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, null);
    long expired =
        frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    assertThat(approvalSql.staleIds(RULES, 200, 0))
        .containsExactlyInAnyOrder(rulesChanged, nullValidity, expired)
        .doesNotContain(historical, running);
    assertThat(staleCleanups.sweep()).isEqualTo(3);
    // 成功终态行离开扫描集合（游标回绕重扫也为空）
    assertThat(approvalSql.staleIds(RULES, 200, 0)).isEmpty();
  }

  @Test void rulesChangedRowFailsStaleOnceWithRulesChangedDetail() {
    long id = frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("审批规则已变化，请重新创建导出");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditDetail("EXPORT_APPROVAL_STALE", id)).contains("reason=rules_changed");
    // 重入：已终态零行零事件
    assertThat(staleCleanups.sweep()).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
  }

  @Test void factsMissingTakesPriorityOverRulesChanged() {
    long id = frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    jdbc.update("update dataset_execution_jobs set approval_fingerprint=null where id=?", id);
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    assertThat(auditDetail("EXPORT_APPROVAL_STALE", id)).contains("reason=facts_missing");
    assertThat(row(id).get("failure")).isEqualTo("审批规则已变化，请重新创建导出");
  }

  @Test void missingValidityFailsWithItsOwnMessageAndStaleAudit() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, null);
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    assertThat(row(id).get("failure")).isEqualTo("批准有效期缺失，请重新创建导出");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
    assertThat(auditDetail("EXPORT_APPROVAL_STALE", id)).contains("reason=approved_validity_missing");
  }

  @Test void expiredApprovalFailsExpiredWithSingleAudit() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    assertThat(row(id).get("failure")).isEqualTo("批准已过期");
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
    assertThat(auditDetail("EXPORT_APPROVAL_EXPIRED", id)).contains("reason=approved_expired");
  }

  @Test void rulesChangedBeatsExpired() {
    long id = frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    assertThat(row(id).get("failure")).isEqualTo("审批规则已变化，请重新创建导出"); // ① 先于 ②
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
  }

  @Test void healthyRowsAreNotTouched() {
    frozenJob(ApprovalState.NOT_REQUIRED, RULES, 5000L, 4_000_000L, null);
    frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    pendingJob(Instant.now().plusSeconds(3600)); // PENDING 归 A5
    assertThat(staleCleanups.sweep()).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
  }

  @Test void a4FirstThenA6ReentryKeepsSingleExpiredEvent() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    assertThat(store.claim(id)).isNull(); // A4 同事务 FAILED
    assertThat(staleCleanups.sweep()).isZero(); // A6 重入零行
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
  }

  @Test void a6FirstThenClaimKeepsSingleExpiredEvent() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    assertThat(store.claim(id)).isNull(); // 执行轴终态拒绝，无新事件
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
  }

  @Test void cancelFirstThenA6ReentryIsNoopAndViceVersa() {
    long cancelledFirst = frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    store.cancel(cancelledFirst, 1L, OWNER);
    assertThat(staleCleanups.sweep()).isZero(); // CANCELLED 不在谓词内
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();

    long staleFirst = frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    store.cancel(staleFirst, 1L, OWNER); // FAILED 不在 QUEUED/RUNNING → no-op
    assertThat(row(staleFirst).get("failure")).isEqualTo("审批规则已变化，请重新创建导出");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
  }
}
