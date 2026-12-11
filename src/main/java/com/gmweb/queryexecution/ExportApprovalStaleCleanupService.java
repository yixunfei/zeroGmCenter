package com.gmweb.queryexecution;

import com.gmweb.queryexecution.approval.ExportApprovalAdmissionRules;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A6 失效审批终态化（H20-EXPORT-APPROVAL-CLAIM-CLEANUP / R1，R5 §9.3）。
 *
 * <p>每轮扫描 ①（事实缺失/规则变化）∪ ③（APPROVED 有效期 NULL）∪ ②（APPROVED 已按 DB
 * 时钟到期）并集的 id，稳定 ORDER BY id、有限 200 行、跨轮轮转游标（推进到最后尝试 id、
 * 末尾回绕；前 200 个持续失败行不得饿死后续 id；进程重启从头恢复，游标不构成授权事实）。
 * 逐行短事务 FOR UPDATE 当前读、锁内重采 DB now 并按 ①→③→② 裁决，以相同分支谓词条件
 * UPDATE 写 FAILED/failure/finishedAt/清租约；更新 1 行才在同事务写自身审计，0 行无自身
 * 事件；审计失败整行回滚。规则版本在每轮 sweep 固定使用同一当前配置值。
 *
 * <p>QUEUED+REJECTED/审批轴 NULL 属迁移或实现缺陷，不在任一分支谓词内——暴露诊断而非
 * 静默当免审；PENDING 归 A5；RUNNING 经候选租约分支恢复，不经本服务。扫描 SQL 以
 * status='QUEUED' 排除历史终态与 RUNNING（H20-CLAIM-CLEANUP-SCAN-STATUS-01），锁内仍重判。
 * 条件更新命中 1 行（本事务持行锁）与 0 行/早退返回路径（锁内见胜者终态、分支谓词不再
 * 命中、重入竞态）均经 {@link ExportApprovalManagedStateCoordinator} 协调外层已托管实体，
 * 避免调用方 flush 旧快照覆盖终态（H20-CLAIM-CLEANUP-MANAGED-STATE-01；R3 补 0 行路径）。
 * 0 行不写自身审计事件。本服务不取计划/租户锁、不触执行用量账本。
 */
@Service
public class ExportApprovalStaleCleanupService {

  /** P-7：每轮最多 200 行（设计容量，不是生产 SLA；60s 骨架由 worker 复用）。 */
  static final int BATCH = 200;
  static final String ACTION_STALE = "EXPORT_APPROVAL_STALE";
  static final String ACTION_EXPIRED = "EXPORT_APPROVAL_EXPIRED";
  static final String FAILURE_RULES = "审批规则已变化，请重新创建导出";
  static final String FAILURE_VALIDITY = "批准有效期缺失，请重新创建导出";
  static final String FAILURE_EXPIRED = "批准已过期";
  private static final String OPERATOR = "export-approval-cleanup";

  private final DatasetJobApprovalSql sql;
  private final ExportApprovalAdmissionRules rules;
  private final AuditService audit;
  private final ExportApprovalManagedStateCoordinator managedState;
  private final TransactionTemplate transactions;
  private final AtomicLong cursor = new AtomicLong();

  public ExportApprovalStaleCleanupService(
      DatasetJobApprovalSql sql,
      ExportApprovalAdmissionRules rules,
      AuditService audit,
      ExportApprovalManagedStateCoordinator managedState,
      PlatformTransactionManager transactionManager) {
    this.sql = sql;
    this.rules = rules;
    this.audit = audit;
    this.managedState = managedState;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /**
   * 有限调度一轮：游标向后推进到最后尝试 id，扫描到末尾（不足整批）下一轮回绕到头；
   * 单行失败仅记录并继续，不中止后续 id。
   */
  public int sweep() {
    String rulesVersion = rules.config().rulesVersion();
    long after = cursor.get();
    List<Long> ids = sql.staleIds(rulesVersion, BATCH, after);
    if (ids.isEmpty() && after != 0) {
      // 游标越过最大 id（尾段已在前几轮处理）：回绕到头再扫一轮，保证前进性。
      after = 0;
      ids = sql.staleIds(rulesVersion, BATCH, 0);
    }
    int cleaned = 0;
    long lastAttempted = after;
    for (long id : ids) {
      try {
        if (cleanupOne(id, rulesVersion)) cleaned++;
      } catch (RuntimeException perRow) {
        System.getLogger(ExportApprovalStaleCleanupService.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "approval-stale-row-failed: jobId={0}（整行回滚，回绕后重试）",
                id,
                perRow);
      }
      lastAttempted = id;
    }
    cursor.set(ids.size() < BATCH ? 0 : lastAttempted);
    return cleaned;
  }

  /** 单行短事务：锁内当前读 + 重采 DB now + ①→③→② 裁决 + 条件更新 + 同事务审计。 */
  public boolean cleanupOne(long jobId, String rulesVersion) {
    Boolean cleaned =
        transactions.execute(
            status -> {
              DatasetJobApprovalSql.ApprovalRow row = sql.lockApprovalRow(jobId);
              if (row == null) return false; // 行不存在：托管实体 flush 命中 0 行，无需协调
              if (!"QUEUED".equals(row.status())) {
                // 锁内当前读已见胜者提交的终态（0 行语义）：协调托管实体，防止调用方后续
                // flush 以旧快照整行回写覆盖。此处本事务已持行锁，refresh 无新等待；0 行
                // 仍无自身事件、返回值不变。
                managedState.coordinateWithHeldRowLock(jobId);
                return false;
              }
              Branch branch = classify(row, rulesVersion, sql.dbNow());
              if (branch == null) {
                // QUEUED 但分支谓词不再命中（审批事实并发变化）：同样协调，防旧审批列回写。
                managedState.coordinateWithHeldRowLock(jobId);
                return false;
              }
              int updated = branch.update(sql, jobId, rulesVersion);
              if (updated != 1) {
                // 重入/竞态零行：无自身事件；托管实体同样协调（本事务已持行锁）。
                managedState.coordinateWithHeldRowLock(jobId);
                return false;
              }
              // 命中 1 行即本事务持该行锁：协调外层已托管实体（若存在），防止调用方
              // 后续 flush 以旧快照整行回写覆盖 FAILED 终态；0 行路径见上方各分支。
              managedState.coordinateWithHeldRowLock(jobId);
              String detail =
                  "jobId="
                      + jobId
                      + ";fp="
                      + fingerprint12(row.fingerprint())
                      + ";rules="
                      + rulesVersion
                      + ";reason="
                      + branch.reason(row);
              try (var context =
                  new BackgroundExecutionContext(
                      row.tenantId(), row.gameId(), null, OPERATOR)) {
                audit.record(OPERATOR, branch.action(), Long.toString(jobId), detail);
              }
              return true;
            });
    return Boolean.TRUE.equals(cleaned);
  }

  /** §9.3 稳定优先级 ①→③→②；扫描快照不裁决类别，类别在锁内按当前读重判。 */
  private static Branch classify(
      DatasetJobApprovalSql.ApprovalRow row, String rulesVersion, Instant dbNow) {
    boolean legalAxis =
        "NOT_REQUIRED".equals(row.approvalState()) || "APPROVED".equals(row.approvalState());
    if (legalAxis
        && (row.rulesVersion() == null
            || !Objects.equals(rulesVersion, row.rulesVersion())
            || row.fingerprint() == null
            || row.allowedMaxRows() == null
            || row.allowedMaxBytes() == null)) return Branch.FACTS_OR_RULES;
    if ("APPROVED".equals(row.approvalState()) && row.approvalValidUntil() == null)
      return Branch.MISSING_VALIDITY;
    if ("APPROVED".equals(row.approvalState())
        && !row.approvalValidUntil().isAfter(dbNow)) return Branch.EXPIRED;
    return null;
  }

  private enum Branch {
    FACTS_OR_RULES(ACTION_STALE) {
      int update(DatasetJobApprovalSql sql, long jobId, String rulesVersion) {
        return sql.staleFactsOrRules(jobId, rulesVersion);
      }

      String reason(DatasetJobApprovalSql.ApprovalRow row) {
        // detail 区分：四事实缺失优先于规则版本变化（R5 §9.3 ①）。
        return row.fingerprint() == null || row.allowedMaxRows() == null
                || row.allowedMaxBytes() == null
            ? "facts_missing"
            : "rules_changed";
      }

      String failure() {
        return FAILURE_RULES;
      }
    },
    MISSING_VALIDITY(ACTION_STALE) {
      int update(DatasetJobApprovalSql sql, long jobId, String rulesVersion) {
        return sql.staleMissingValidity(jobId);
      }

      String reason(DatasetJobApprovalSql.ApprovalRow row) {
        return "approved_validity_missing";
      }

      String failure() {
        return FAILURE_VALIDITY;
      }
    },
    EXPIRED(ACTION_EXPIRED) {
      int update(DatasetJobApprovalSql sql, long jobId, String rulesVersion) {
        return sql.staleExpired(jobId);
      }

      String reason(DatasetJobApprovalSql.ApprovalRow row) {
        return "approved_expired";
      }

      String failure() {
        return FAILURE_EXPIRED;
      }
    };

    private final String action;

    Branch(String action) {
      this.action = action;
    }

    String action() {
      return action;
    }

    abstract int update(DatasetJobApprovalSql sql, long jobId, String rulesVersion);

    abstract String reason(DatasetJobApprovalSql.ApprovalRow row);

    abstract String failure();
  }

  private static String fingerprint12(String fingerprint) {
    return fingerprint == null ? "" : fingerprint.substring(0, Math.min(12, fingerprint.length()));
  }
}
