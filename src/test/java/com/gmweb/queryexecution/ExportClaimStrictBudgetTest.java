package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.approval.ApprovalState;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 疑问：P-6 strict 开启时，冻结预算高于/等于当前 ExecutionLimits 的领取行为分别是什么？
 * 最小用例：相等放行；行超限→FAILED+EXPORT_APPROVAL_STALE（'批准预算已低于当前配置'）；
 * 字节超限同终态；strict 下过期 RUNNING 恢复仍不过 strict 门。默认 off 的放行在
 * ExportClaimApprovalGateTest（同基线另一上下文）覆盖。证据类型：真实 H2 事务 + 唯一
 * 审计计数；不重估/改写冻结预算、format、指纹、规则版本。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-approval-claim-cleanup-strict;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500",
    "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096",
    "app.platform.query.approval-approved-ttl-seconds=3600",
    "app.platform.export.approval.strict-budget-on-claim=true"})
class ExportClaimStrictBudgetTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired DatasetJobStore store;

  @Test void strictOnEqualBudgetIsClaimed() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 500L, 4096L, Instant.now().plusSeconds(3600));
    assertThat(store.claim(id)).isNotNull();
    assertThat(row(id).get("status")).isEqualTo("RUNNING");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  @Test void strictOnFrozenRowsAboveLimitsFailsStaleWithoutRewritingFrozenFacts() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 501L, 4096L, Instant.now().plusSeconds(3600));
    assertThat(store.claim(id)).isNull();
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("批准预算已低于当前配置");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(row.get("allowed_max_rows")).isEqualTo(501L); // 不重估改写冻结事实
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
    // 终态行重入不再产生第二事件
    assertThat(store.claim(id)).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
  }

  @Test void strictOnFrozenBytesAboveLimitsFailsStale() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 500L, 4097L, Instant.now().plusSeconds(3600));
    assertThat(store.claim(id)).isNull();
    assertThat(row(id).get("failure")).isEqualTo("批准预算已低于当前配置");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
  }

  @Test void strictOnExpiredRunningRecoverySkipsStrictGateAndKeepsFrozenFacts() {
    long id = frozenJob(ApprovalState.APPROVED, RULES, 501L, 4097L, Instant.now().plusSeconds(3600));
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='dead',"
            + " lease_until=? where id=?",
        Timestamp.from(Instant.now().minusSeconds(5)),
        id);
    var recovered = store.claim(id);
    assertThat(recovered).isNotNull(); // 恢复分支不复审 strict（R5 §5.4 独立恢复分支）
    assertThat(recovered.getStatus()).isEqualTo("RUNNING");
    assertThat(recovered.getAllowedMaxRows()).isEqualTo(501L);
    assertThat(recovered.getAllowedMaxBytes()).isEqualTo(4097L);
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }
}
