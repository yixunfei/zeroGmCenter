package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.approval.ApprovalState;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H20-CLAIM-CLEANUP-MANAGED-STATE-01 真实事务反例（R2）。
 *
 * <p>疑问：外层 JPA 事务已托管 DatasetJob 时，A5/A6 以默认 REQUIRED 参与外层事务完成
 * native UPDATE，调用方随后对同一托管实体修改无关字段（name）并 flush——是否因全列更新把
 * 内存旧值（QUEUED/failure=NULL/finished_at=NULL/租约）回写数据库，使终态丢失而终态审计
 * 保留？最小用例：外层 TransactionTemplate（真实 Spring 事务）内 find→timeoutOne/cleanupOne
 * →setName→saveAndFlush→提交/回滚。证据类型：真实事务 + 真实 flush（非 mock/非源码推断）。
 *
 * <p>修复后须同时成立：（1）提交路径状态/审计一致且调用方未提交 name 保留；（2）外层回滚
 * 连同状态与审计一起回滚——证明协调在参与事务内完成，无 REQUIRES_NEW/独立提交；（3）0 行
 * 路径（并发胜者先提交后同一服务返回 false）同样协调托管实体，旧快照 flush 不覆盖胜者
 * 终态（H20-CLAIM-CLEANUP-MANAGED-STATE-01 R3）；（4）调用方与胜者写同一列时按既定逐列
 * 最后提交者语义胜出，不引入新裁决链。
 */
class ExportApprovalManagedStateTest extends AbstractExportApprovalClaimCleanupTest {
  @Autowired ExportApprovalPendingTimeoutService pendingTimeouts;
  @Autowired ExportApprovalStaleCleanupService staleCleanups;
  @Autowired TransactionTemplate outer;
  @Autowired PlatformTransactionManager transactionManager;

  @Test void a5OuterFlushKeepsTerminalStateAuditAndCallerChange() {
    long id = pendingJob(Instant.now().minusSeconds(5));
    outer.execute(status -> {
      DatasetJob job = jobs.findById(id).orElseThrow(); // 外层托管实体（QUEUED+PENDING）
      assertThat(pendingTimeouts.timeoutOne(id)).isTrue(); // REQUIRED 参与本事务
      job.setName("caller-uncommitted-name"); // 终态化之后的调用方修改
      jobs.saveAndFlush(job); // 触发托管实体 flush
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("CANCELLED"); // 终态不被旧快照回写
    assertThat(row.get("failure")).isEqualTo("审批待决超时");
    assertThat(row.get("approval_state")).isEqualTo("PENDING"); // 审批轴保留
    assertThat(jobs.findById(id).orElseThrow().getName()).isEqualTo("caller-uncommitted-name");
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
  }

  @Test void a5OuterRollbackRestoresQueuedAndDropsAudit() {
    long id = pendingJob(Instant.now().minusSeconds(5));
    outer.execute(status -> {
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(pendingTimeouts.timeoutOne(id)).isTrue();
      job.setName("caller-rollback-name");
      jobs.saveAndFlush(job);
      status.setRollbackOnly(); // 外层整体回滚
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("QUEUED"); // 状态与审计一起回滚
    assertThat(row.get("failure")).isNull();
    assertThat(jobs.findById(id).orElseThrow().getName()).isEqualTo("claim-cleanup");
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isZero();
  }

  @Test void a6OuterFlushKeepsFailedStateAuditAndCallerChange() {
    long id =
        frozenJob(
            ApprovalState.APPROVED,
            "rules-old-v1",
            5000L,
            4_000_000L,
            Instant.now().plusSeconds(3600));
    outer.execute(status -> {
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(staleCleanups.cleanupOne(id, RULES)).isTrue();
      job.setName("caller-uncommitted-name");
      jobs.saveAndFlush(job);
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("审批规则已变化，请重新创建导出");
    assertThat(jobs.findById(id).orElseThrow().getName()).isEqualTo("caller-uncommitted-name");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
  }

  @Test void a6OuterRollbackRestoresQueuedAndDropsAudit() {
    long id =
        frozenJob(
            ApprovalState.APPROVED,
            "rules-old-v1",
            5000L,
            4_000_000L,
            Instant.now().plusSeconds(3600));
    outer.execute(status -> {
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(staleCleanups.cleanupOne(id, RULES)).isTrue();
      job.setName("caller-rollback-name");
      jobs.saveAndFlush(job);
      status.setRollbackOnly();
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("QUEUED");
    assertThat(row.get("failure")).isNull();
    assertThat(jobs.findById(id).orElseThrow().getName()).isEqualTo("claim-cleanup");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  /**
   * R3 零行竞争（A5）：外层先托管 QUEUED+PENDING，独立事务胜者 A5 终态化并提交；外层再调
   * 同一服务条件已不命中（0 行），随后旧托管实体 setName 并 flush——终态/审批轴/清租约与
   * 胜者审计必须保留，0 行本身不写自身事件，调用方 name 同时成立。
   */
  @Test void a5ZeroRowRaceKeepsWinnerTerminalStateAuditAndCallerChange() {
    long id = pendingJob(Instant.now().minusSeconds(5));
    TransactionTemplate winner = requiresNew();
    outer.execute(status -> {
      DatasetJob stale = jobs.findById(id).orElseThrow(); // 外层托管（QUEUED 旧快照）
      assertThat(Boolean.TRUE.equals(winner.execute(inner -> pendingTimeouts.timeoutOne(id))))
          .isTrue(); // 独立事务提交 CANCELLED+审计
      assertThat(pendingTimeouts.timeoutOne(id)).isFalse(); // 0 行：条件已被胜者消费
      stale.setName("caller-name-after-lost-race");
      jobs.saveAndFlush(stale); // 触发旧托管实体整列 flush
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("CANCELLED"); // 胜者终态不被旧快照回写
    assertThat(row.get("failure")).isEqualTo("审批待决超时");
    assertThat(row.get("approval_state")).isEqualTo("PENDING"); // 审批轴保留
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull(); // 清租约
    assertThat(jobs.findById(id).orElseThrow().getName())
        .isEqualTo("caller-name-after-lost-race"); // 调用方未提交修改保留
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1); // 胜者审计恰一份
  }

  /** R3 零行竞争（A6）：胜者先提交 FAILED 后外层 cleanupOne 早退返回 false，同上断言。 */
  @Test void a6ZeroRowRaceKeepsWinnerTerminalStateAuditAndCallerChange() {
    long id =
        frozenJob(
            ApprovalState.APPROVED,
            "rules-old-v1",
            5000L,
            4_000_000L,
            Instant.now().plusSeconds(3600));
    TransactionTemplate winner = requiresNew();
    outer.execute(status -> {
      DatasetJob stale = jobs.findById(id).orElseThrow();
      assertThat(Boolean.TRUE.equals(winner.execute(inner -> staleCleanups.cleanupOne(id, RULES))))
          .isTrue();
      assertThat(staleCleanups.cleanupOne(id, RULES)).isFalse(); // 非 QUEUED 早退（0 行语义）
      stale.setName("caller-name-after-lost-race");
      jobs.saveAndFlush(stale);
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("审批规则已变化，请重新创建导出");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(jobs.findById(id).orElseThrow().getName())
        .isEqualTo("caller-name-after-lost-race");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
  }

  /**
   * 同列写写冲突语义：胜者已把 status 置为 CANCELLED 后，调用方在托管实体上显式改回
   * status——按既定逐列最后提交者语义，调用方显式同列写在其 flush/提交时胜出；胜者未被
   * 调用方修改的终态列（failure 等）保留。不引入新的裁决链，不加状态机裁决。
   */
  @Test void callerSameColumnExplicitWriteWinsAsLastCommitter() {
    long id = pendingJob(Instant.now().minusSeconds(5));
    TransactionTemplate winner = requiresNew();
    outer.execute(status -> {
      DatasetJob stale = jobs.findById(id).orElseThrow();
      assertThat(Boolean.TRUE.equals(winner.execute(inner -> pendingTimeouts.timeoutOne(id))))
          .isTrue();
      assertThat(pendingTimeouts.timeoutOne(id)).isFalse();
      stale.setName("caller-name-after-lost-race");
      stale.setStatus("QUEUED"); // 与胜者同一列：真实写写冲突，最后提交者胜出
      jobs.saveAndFlush(stale);
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("QUEUED"); // 调用方显式同列写胜出
    assertThat(row.get("failure")).isEqualTo("审批待决超时"); // 胜者其余终态列保留
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
  }

  private TransactionTemplate requiresNew() {
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction;
  }
}
