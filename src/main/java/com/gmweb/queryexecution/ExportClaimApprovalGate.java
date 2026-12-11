package com.gmweb.queryexecution;

import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ExportApprovalAdmissionRules;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.AuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 首次领取的锁内审批门（H20-EXPORT-APPROVAL-CLAIM-CLEANUP / R1，R5 §5.4 步骤 2–4）。
 *
 * <p>仅对 QUEUED 行的首次领取生效；RUNNING 租约过期恢复分支不经本门（不复审审批轴/
 * 有效期/规则/strict）。调用前提：调用方（claim）已持有行锁且行状态为 QUEUED——本方法
 * 不做执行轴判断。候选扫描结果不是授权事实，全部条件在锁内以当前读重判：
 *
 * <ul>
 *   <li>审批轴不属 NOT_REQUIRED/APPROVED：返回不可领取（PENDING 由 A5 负责；
 *       QUEUED+REJECTED/NULL 审批轴属迁移或实现缺陷，记录诊断且绝不当作免审放行）；</li>
 *   <li>四事实缺失或规则版本不等、APPROVED 有效期 NULL：返回不可领取，交 A6 终态化，
 *       不在 claim 内写终态（避免与 A6 双写竞争）；</li>
 *   <li>其余合法 APPROVED 锁前过期（仅扫描有效、锁内过期的竞态）：A4 同事务
 *       FAILED+'批准已过期'+finishedAt/清租约+EXPORT_APPROVAL_EXPIRED，返回不可领取；</li>
 *   <li>strict（P-6，默认 off）开启且冻结任一预算高于当前 ExecutionLimits：同事务
 *       FAILED+'批准预算已低于当前配置'+EXPORT_APPROVAL_STALE，返回不可领取；不重估/
 *       改写预算、format、指纹、规则版本。</li>
 * </ul>
 *
 * <p>A4/strict 终态写入复用 claim 事务内已加载的托管实体（行锁当前读，非旧快照回写），
 * 审计在同一事务内、以被处理行的租户/游戏为上下文（后台无租户上下文时不得默认写租户1）。
 */
@Service
public class ExportClaimApprovalGate {

  static final String ACTION_EXPIRED = "EXPORT_APPROVAL_EXPIRED";
  static final String ACTION_STALE = "EXPORT_APPROVAL_STALE";
  static final String FAILURE_EXPIRED = "批准已过期";
  static final String FAILURE_STRICT = "批准预算已低于当前配置";
  private static final String GATE_OPERATOR = "export-approval-gate";

  private final DatasetJobApprovalSql sql;
  private final ExportApprovalAdmissionRules rules;
  private final ExecutionLimits limits;
  private final AuditService audit;
  private final boolean strictBudgetOnClaim;

  public ExportClaimApprovalGate(
      DatasetJobApprovalSql sql,
      ExportApprovalAdmissionRules rules,
      ExecutionLimits limits,
      AuditService audit,
      @Value("${app.platform.export.approval.strict-budget-on-claim:false}")
          boolean strictBudgetOnClaim) {
    this.sql = sql;
    this.rules = rules;
    this.limits = limits;
    this.audit = audit;
    this.strictBudgetOnClaim = strictBudgetOnClaim;
  }

  /**
   * §5.4 步骤 2–4：QUEUED 行锁内重判。返回 true 才允许首次领取；A4/strict 在本事务写
   * 终态与审计后返回 false。终态写入或审计失败会随 claim 事务整体回滚。
   */
  public boolean admitsFirstClaim(DatasetJob job) {
    ApprovalState axis = job.getApprovalState();
    if (axis != ApprovalState.NOT_REQUIRED && axis != ApprovalState.APPROVED) {
      if (axis == null || axis == ApprovalState.REJECTED)
        System.getLogger(ExportClaimApprovalGate.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "claim-illegal-approval-axis: jobId={0}, status=QUEUED, approvalState={1}"
                    + "（迁移或实现缺陷，暴露诊断，不当作免审放行）",
                job.getId(),
                axis);
      return false; // PENDING 归 A5；其余交 A6 或缺陷诊断，claim 不领取。
    }
    if (factsIncomplete(job)) return false; // A6①
    if (axis == ApprovalState.APPROVED && job.getApprovalValidUntil() == null) return false; // A6③
    if (axis == ApprovalState.APPROVED && sql.approvedExpired(job.getId())) {
      finishApprovalTerminal(job, FAILURE_EXPIRED, ACTION_EXPIRED, "approved_expired");
      return false; // A4
    }
    if (strictBudgetOnClaim
        && (job.getAllowedMaxRows() > limits.rows()
            || job.getAllowedMaxBytes() > limits.bytes())) {
      finishApprovalTerminal(job, FAILURE_STRICT, ACTION_STALE, "strict_budget_below_config");
      return false; // P-6
    }
    return true;
  }

  private boolean factsIncomplete(DatasetJob job) {
    return job.getApprovalFingerprint() == null
        || job.getAllowedMaxRows() == null
        || job.getAllowedMaxBytes() == null
        || !rules.config().rulesVersion().equals(job.getApprovalRulesVersion());
  }

  private void finishApprovalTerminal(
      DatasetJob job, String failure, String action, String reason) {
    job.setStatus("FAILED");
    job.setFailure(failure);
    job.setFinishedAt(java.time.Instant.now());
    job.setLeaseToken(null);
    job.setLeaseUntil(null);
    String detail =
        "jobId=" + job.getId() + ";fp=" + fingerprint12(job) + ";rules="
            + rules.config().rulesVersion() + ";reason=" + reason;
    try (var context =
        new BackgroundExecutionContext(
            job.getTenantId(), job.getGameId(), null, GATE_OPERATOR)) {
      audit.record(GATE_OPERATOR, action, Long.toString(job.getId()), detail);
    }
  }

  private static String fingerprint12(DatasetJob job) {
    String fingerprint = job.getApprovalFingerprint();
    return fingerprint == null ? "" : fingerprint.substring(0, Math.min(12, fingerprint.length()));
  }
}
