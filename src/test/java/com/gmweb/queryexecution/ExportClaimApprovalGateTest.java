package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.approval.ApprovalState;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 疑问：候选之后规则/有效期变化，claim 行锁内是否重判？A4/合法首次领取/恢复分支协议
 * 是否保持？最小用例：候选后改行再 claim；APPROVED 锁前过期→A4；PENDING/事实缺失→null
 * 交 A6；合法两审批态领取协议；RUNNING 未过期拒绝、过期恢复不动冻结事实且退款旧日、
 * 旧 token 隔离。证据类型：真实 H2 事务与行级断言 + audit_logs 计数（A4 唯一事件）。
 */
class ExportClaimApprovalGateTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired DatasetJobStore store;

  @Test void legalApprovedFirstClaimKeepsOriginalProtocol() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    var claimed = store.claim(id);
    assertThat(claimed).isNotNull();
    assertThat(claimed.getStatus()).isEqualTo("RUNNING");
    assertThat(claimed.getLeaseToken()).isNotBlank();
    assertThat(claimed.getLeaseUntil()).isAfter(Instant.now().plusSeconds(60));
    assertThat(claimed.getAttempts()).isEqualTo(1);
    assertThat(claimed.getQuotaDay()).isEqualTo(LocalDate.now(ZoneOffset.UTC).toString());
    assertThat(claimed.getRowCount()).isZero();
    assertThat(claimed.getByteCount()).isZero();
    assertThat(claimed.getApprovalValidUntil()).isNotNull(); // 领取不改写冻结事实
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  @Test void legalNotRequiredFrozenRowIsClaimable() {
    // 显式构造合法冻结行：生产受理入口在字节 UNKNOWN 下不可达 NOT_REQUIRED（既有结论）。
    long id = frozenJob(ApprovalState.NOT_REQUIRED, RULES, 5000L, 4_000_000L, null);
    assertThat(store.claim(id)).isNotNull();
    assertThat(row(id).get("status")).isEqualTo("RUNNING");
  }

  @Test void pendingRowsAreNeverClaimed() {
    long id = pendingJob(Instant.now().plusSeconds(3600));
    assertThat(store.claim(id)).isNull();
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("QUEUED");
    assertThat(row.get("approval_state")).isEqualTo("PENDING");
    assertThat(row.get("lease_token")).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isZero(); // A5 负责该终态
  }

  @Test void candidateRulesDriftIsRejudgedInsideClaimLockAndLeftToA6() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    // 候选扫描后规则版本变化（候选结果不是授权事实）
    jdbc.update("update dataset_execution_jobs set approval_rules_version='rules-old-v1' where id=?", id);
    assertThat(store.claim(id)).isNull();
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("QUEUED"); // 不在 claim 内写终态，交 A6
    assertThat(row.get("lease_token")).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  @Test void candidateExpiryDriftIsFailedAsA4InsideClaimLockWithUniqueAudit() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    jdbc.update(
        "update dataset_execution_jobs set approval_valid_until=? where id=?",
        Timestamp.from(Instant.now().minusSeconds(5)),
        id);
    assertThat(store.claim(id)).isNull();
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("批准已过期");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
    // 已终态行重入：执行轴拒绝，不再产生第二个事件
    assertThat(store.claim(id)).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
  }

  @Test void approvedNullValidityIsNotClaimedAndLeftToA6() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, null);
    assertThat(store.claim(id)).isNull();
    assertThat(row(id).get("status")).isEqualTo("QUEUED");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  @Test void runningWithLiveLeaseIsRejected() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='held',"
            + " lease_until=? where id=?",
        Timestamp.from(Instant.now().plusSeconds(60)),
        id);
    assertThat(store.claim(id)).isNull();
    assertThat(row(id).get("lease_token")).isEqualTo("held");
  }

  @Test void expiredRunningRecoverySkipsApprovalChecksAndKeepsFrozenFacts() {
    long id = frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, Instant.now().minusSeconds(5));
    // 恢复时规则已旧、批准已过期、strict（另一上下文）无关：恢复分支仍进行，不复审审批轴。
    String oldToken = "old-token";
    String oldDay = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
    jdbc.update("insert into dataset_export_usage(tenant_id, usage_day, used_rows) values(1, ?, 10)", oldDay);
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token=?, lease_until=?,"
            + " attempts=1, quota_day=?, quota_tracked=true, row_count=10 where id=?",
        oldToken,
        Timestamp.from(Instant.now().minusSeconds(5)),
        oldDay,
        id);
    var recovered = store.claim(id);
    assertThat(recovered).isNotNull();
    assertThat(recovered.getStatus()).isEqualTo("RUNNING");
    assertThat(recovered.getLeaseToken()).isNotEqualTo(oldToken);
    assertThat(recovered.getAttempts()).isEqualTo(2);
    assertThat(recovered.getQuotaDay()).isEqualTo(LocalDate.now(ZoneOffset.UTC).toString());
    assertThat(recovered.getQuotaDay()).isNotEqualTo(oldDay);
    // 冻结列不被改写
    assertThat(recovered.getAllowedMaxRows()).isEqualTo(5000L);
    assertThat(recovered.getApprovalRulesVersion()).isEqualTo("rules-old-v1");
    assertThat(recovered.getApprovalValidUntil()).isBefore(Instant.now());
    // 旧日退款：恢复把旧日已占用 10 行退回账本（used_rows 回到 0）
    assertThat(jdbc.queryForObject(
            "select used_rows from dataset_export_usage where tenant_id=1 and usage_day=?",
            Integer.class,
            oldDay))
        .isZero();
    // 旧 token 无权推进新持有人的行
    org.assertj.core.api.Assertions
        .assertThatThrownBy(() -> store.progress(id, oldToken, 5, 100))
        .isInstanceOf(IllegalStateException.class);
    var newToken = recovered.getLeaseToken();
    store.progress(id, newToken, 5, 100);
    assertThat(jdbc.queryForObject(
            "select row_count from dataset_execution_jobs where id=?", Integer.class, id))
        .isEqualTo(5);
  }

  @Test void firstClaimAboveAttemptsThresholdFails() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().plusSeconds(3600));
    jdbc.update("update dataset_execution_jobs set attempts=3 where id=?", id);
    assertThat(store.claim(id)).isNull();
    assertThat(row(id).get("status")).isEqualTo("FAILED");
    assertThat(row(id).get("failure")).isEqualTo("任务恢复次数超过上限，请重新创建");
  }
}
