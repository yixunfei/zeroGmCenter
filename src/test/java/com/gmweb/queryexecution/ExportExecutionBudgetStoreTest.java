package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.queryexecution.approval.ApprovalState;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 疑问（H20-EXPORT-APPROVAL-EXECUTION-BUDGET / R1，R5 §4.3 progress 行/字节校验、§4.4 恢复重领）：
 * Store.progress 校验与恢复重领是否读取任务行冻结 allowed_max_rows/allowed_max_bytes？
 *
 * <p>最小用例：冻结 1000/8192 的任务在全局 500/4096 下上报 900 行/5000 字节（应通过）；
 * 冻结 400/1024 的任务在全局 500/4096 下上报 450 行/2000 字节（应拒绝）；
 * 过期 RUNNING 恢复后继续按同一冻结列校验且不重算预算、不改指纹。
 *
 * <p>证据类型：真实 H2 短事务（DatasetJobStore）+ 数据库行与额度账本实读；不 mock 校验逻辑。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-execution-budget;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500",
    "app.data-platform.export.daily-rows=5000",
    "app.data-platform.export.max-bytes=4096",
    "app.platform.query.approval-approved-ttl-seconds=3600"})
class ExportExecutionBudgetStoreTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired DatasetJobStore store;

  @Test void progressUsesFrozenBudgetWhenGlobalConfigIsTighter() {
    long id = frozenJob(ApprovalState.NOT_REQUIRED, RULES, 1_000L, 8_192L, null);
    var claimed = store.claim(id);
    assertThat(claimed).isNotNull();

    // 全局 500 行/4096 字节会拒绝；冻结 1000/8192 必须放行。
    store.progress(id, claimed.getLeaseToken(), 900, 5_000);

    assertThat(rowCount(id)).isEqualTo(900L);
    assertThat(byteCount(id)).isEqualTo(5_000L);
    assertThat(usedRows()).isEqualTo(900);
    // 冻结值仍是第二道防线的上界。
    assertThatThrownBy(() -> store.progress(id, claimed.getLeaseToken(), 1_001, 5_000))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.progress(id, claimed.getLeaseToken(), 900, 8_193))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(rowCount(id)).isEqualTo(900L);
  }

  @Test void progressRejectsAboveFrozenBudgetWhenGlobalConfigIsLooser() {
    long id = frozenJob(ApprovalState.NOT_REQUIRED, RULES, 400L, 1_024L, null);
    var claimed = store.claim(id);
    assertThat(claimed).isNotNull();

    // 全局 500 行/4096 字节会放行；冻结 400/1024 必须拒绝，且不落额度。
    assertThatThrownBy(() -> store.progress(id, claimed.getLeaseToken(), 450, 1_024))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.progress(id, claimed.getLeaseToken(), 400, 2_000))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(usedRows()).isZero();
    assertThat(rowCount(id)).isZero();

    // 恰等冻结值是合法边界。
    store.progress(id, claimed.getLeaseToken(), 400, 1_024);
    assertThat(rowCount(id)).isEqualTo(400L);
    assertThat(usedRows()).isEqualTo(400);
  }

  @Test void recoveredClaimKeepsFrozenBudgetAndFingerprint() {
    long id =
        frozenJob(ApprovalState.APPROVED, RULES, 1_000L, 8_192L, Instant.now().plusSeconds(3_600));
    String oldDay = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();
    jdbc.update(
        "insert into dataset_export_usage(tenant_id, usage_day, used_rows) values(1, ?, 50)", oldDay);
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='dead-token', lease_until=?,"
            + " attempts=1, quota_day=?, quota_tracked=true, row_count=50 where id=?",
        Timestamp.from(Instant.now().minusSeconds(5)),
        oldDay,
        id);

    var recovered = store.claim(id);
    assertThat(recovered).isNotNull(); // 恢复分支：不复审审批/有效期/规则，不重估预算
    assertThat(recovered.getAllowedMaxRows()).isEqualTo(1_000L);
    assertThat(recovered.getAllowedMaxBytes()).isEqualTo(8_192L);
    assertThat(recovered.getApprovalFingerprint()).isEqualTo(FINGERPRINT);
    assertThat(recovered.getApprovalRulesVersion()).isEqualTo(RULES);

    // 恢复后仍按同一冻结列校验：全局 500/4096 下上报 900/5000 通过。
    store.progress(id, recovered.getLeaseToken(), 900, 5_000);
    assertThat(rowCount(id)).isEqualTo(900L);
    assertThat(allowedRows(id)).isEqualTo(1_000L);
    assertThat(allowedBytes(id)).isEqualTo(8_192L);
    assertThat(
            jdbc.queryForObject(
                "select approval_fingerprint from dataset_execution_jobs where id=?", String.class, id))
        .isEqualTo(FINGERPRINT);
  }

  private long usedRows() {
    return jdbc.queryForObject(
        "select coalesce(sum(used_rows),0) from dataset_export_usage", Long.class);
  }

  private long rowCount(long id) {
    return jdbc.queryForObject("select row_count from dataset_execution_jobs where id=?", Long.class, id);
  }

  private long byteCount(long id) {
    return jdbc.queryForObject(
        "select byte_count from dataset_execution_jobs where id=?", Long.class, id);
  }

  private long allowedRows(long id) {
    return jdbc.queryForObject(
        "select allowed_max_rows from dataset_execution_jobs where id=?", Long.class, id);
  }

  private long allowedBytes(long id) {
    return jdbc.queryForObject(
        "select allowed_max_bytes from dataset_execution_jobs where id=?", Long.class, id);
  }
}
