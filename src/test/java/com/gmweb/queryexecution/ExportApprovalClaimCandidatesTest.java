package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.approval.ApprovalState;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 疑问：§9.3 候选查询在真实 SQL 下是否只放行审批允许的 QUEUED 与过期 RUNNING？
 * 最小用例：正例（两合法审批态、过期 RUNNING）+ 反例（PENDING/旧规则/事实 NULL/
 * NULL 有效期/已到期/未过期 RUNNING）。证据类型：H2 真实执行候选 SQL（非 mock、
 * 非字符串比对）；MySQL 侧同谓词由 ExportClaimCleanupMysqlTest 覆盖。
 */
class ExportApprovalClaimCandidatesTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired DatasetJobApprovalSql sql;

  @Test void candidatesIncludeBothLegalApprovalStatesInStableIdOrder() {
    long approved = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, later());
    long notRequired = frozenJob(ApprovalState.NOT_REQUIRED, RULES, 5000L, 4_000_000L, null);
    // 稳定 id 升序 = 插入序（先建者 id 小）
    assertThat(sql.claimableIds(RULES, 10)).containsExactly(approved, notRequired);
  }

  @Test void candidatesExcludePendingOldRulesNullFactsNullValidityAndExpired() {
    frozenJob(ApprovalState.PENDING, RULES, 5000L, 4_000_000L, null);
    frozenJob(ApprovalState.APPROVED, "rules-old-v1", 5000L, 4_000_000L, later());
    long noFingerprint = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, later());
    long noRows = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, later());
    long noBytes = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, later());
    jdbc.update("update dataset_execution_jobs set approval_fingerprint=null where id=?", noFingerprint);
    jdbc.update("update dataset_execution_jobs set allowed_max_rows=null where id=?", noRows);
    jdbc.update("update dataset_execution_jobs set allowed_max_bytes=null where id=?", noBytes);
    frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, null); // NULL 有效期
    frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5)); // 已到期
    assertThat(sql.claimableIds(RULES, 50)).isEmpty();
  }

  @Test void runningRowsAreExcludedUntilLeaseExpiresRegardlessOfApprovalAxis() {
    long running = frozenJob(ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, later());
    long expiredRunning = frozenJob(ApprovalState.PENDING, RULES, 5000L, 4_000_000L, null);
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='live',"
            + " lease_until=? where id=?",
        java.sql.Timestamp.from(Instant.now().plusSeconds(60)),
        running);
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='dead',"
            + " lease_until=? where id=?",
        java.sql.Timestamp.from(Instant.now().minusSeconds(5)),
        expiredRunning);
    // 独立租约分支：恢复资格与审批轴无关（恢复分支不复审审批），也不要求审批事实。
    assertThat(sql.claimableIds(RULES, 10)).containsExactly(expiredRunning);
  }

  @Test void candidateScanIsBoundedAndIdOrdered() {
    for (int i = 0; i < 6; i++) frozenJob(ApprovalState.NOT_REQUIRED, RULES, 5000L, 4_000_000L, null);
    assertThat(sql.claimableIds(RULES, 4)).hasSize(4);
    assertThat(sql.claimableIds(RULES, 100)).hasSize(6);
  }

  private static Instant later() {
    return Instant.now().plusSeconds(3600);
  }
}
