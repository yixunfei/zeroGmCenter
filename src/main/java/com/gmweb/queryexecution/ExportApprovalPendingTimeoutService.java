package com.gmweb.queryexecution;

import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.AuditService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A5 待决超时终态化（H20-EXPORT-APPROVAL-CLAIM-CLEANUP / R1，R5 §5.6）。
 *
 * <p>按数据库时钟选 QUEUED+PENDING 且非 NULL 待决期限已到的行（NULL TTL 不超时，P-2），
 * 逐行短事务条件更新：CANCELLED+'审批待决超时'+finishedAt+清租约，审批轴保留 PENDING；
 * 仅更新 1 行才在同事务写 EXPORT_APPROVAL_PENDING_TIMEOUT（审计失败整行回滚，下一轮可
 * 重试）；0 行不审计、不预留/退款审批用量、不改判 FAILED 或普通 EXPIRED。
 *
 * <p>sweep 只做有限调度与逐行故障隔离（单行失败不中止整轮）；不取计划/租户锁，不触执行
 * 用量账本。与 approve/reject/cancel 的先后由条件更新谓词裁决：裁决/取消先提交则本服务
 * 零行；本服务先终态化则裁决按 §5.5 分类（409 语义），cancel 状态 no-op。
 * 条件更新命中 1 行（本事务持行锁）与 0 行返回路径（含并发胜者已提交终态的竞争）均经
 * {@link ExportApprovalManagedStateCoordinator} 协调外层已托管实体，避免调用方 flush 旧快照
 * 覆盖终态（H20-CLAIM-CLEANUP-MANAGED-STATE-01；R3 补 0 行路径）。0 行不写自身审计事件。
 */
@Service
public class ExportApprovalPendingTimeoutService {

  /** P-7：每轮有限批量（设计容量，不是生产 SLA）。 */
  static final int BATCH = 200;
  static final String ACTION = "EXPORT_APPROVAL_PENDING_TIMEOUT";
  private static final String OPERATOR = "export-approval-timeout";

  private final DatasetJobApprovalSql sql;
  private final AuditService audit;
  private final ExportApprovalManagedStateCoordinator managedState;
  private final TransactionTemplate transactions;

  public ExportApprovalPendingTimeoutService(
      DatasetJobApprovalSql sql,
      AuditService audit,
      ExportApprovalManagedStateCoordinator managedState,
      PlatformTransactionManager transactionManager) {
    this.sql = sql;
    this.audit = audit;
    this.managedState = managedState;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** 有限调度一轮：单行失败仅记录并继续，不中止后续行。 */
  public int sweep() {
    int timedOut = 0;
    for (long id : sql.pendingTimeoutIds(BATCH)) {
      try {
        if (timeoutOne(id)) timedOut++;
      } catch (RuntimeException perRow) {
        System.getLogger(ExportApprovalPendingTimeoutService.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "approval-pending-timeout-row-failed: jobId={0}（整行回滚，下一轮重试）",
                id,
                perRow);
      }
    }
    return timedOut;
  }

  /** 单行短事务：条件更新 1 行才同事务审计；审计租户与被处理行一致。 */
  public boolean timeoutOne(long jobId) {
    Boolean updated =
        transactions.execute(
            status -> {
              if (sql.timeoutPending(jobId) != 1) {
                // 0 行：条件已被并发胜者消费（或未到期/行已消失）。当前事务若已托管同一
                // 实体必须协调，否则调用方后续 flush 会以旧快照整行回写覆盖胜者已提交的
                // CANCELLED 终态（H20-CLAIM-CLEANUP-MANAGED-STATE-01，R3）；无托管实体
                // 时协调零操作。0 行仍不审计、不写任何事件、返回值不变（非成功）。
                managedState.coordinateOnZeroRow(jobId);
                return false;
              }
              // 命中 1 行即本事务持该行锁：协调外层已托管实体（若存在），防止调用方
              // 后续 flush 以旧快照整行回写覆盖 CANCELLED 终态；0 行路径见上方分支。
              managedState.coordinateWithHeldRowLock(jobId);
              long[] tenant = sql.tenantOf(jobId);
              try (var context =
                  new BackgroundExecutionContext(tenant[0], tenant[1], null, OPERATOR)) {
                audit.record(
                    OPERATOR,
                    ACTION,
                    Long.toString(jobId),
                    "jobId=" + jobId + ";reason=pending_timeout");
              }
              return true;
            });
    return Boolean.TRUE.equals(updated);
  }
}
