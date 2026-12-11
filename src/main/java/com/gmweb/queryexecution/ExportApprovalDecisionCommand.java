package com.gmweb.queryexecution;

/**
 * 审批裁决内核的输入命令（R5 §5.5/§10.1）。
 *
 * <p>命令只携带请求方可提供的裁决参数（目标任务 id、裁决方向、请求方提交的审批指纹）；
 * 租户与审批人身份一律由内核从已验证安全上下文解析，不接受请求者自报身份。
 * 指纹在此保持调用方原样（含合法大写 hex），规范化为小写与格式校验由内核在触行前完成。
 * 裁决方向必须显式：verdict 为 null 是受控输入错误（构造边界即拒绝，不触任何数据库行、
 * 不写审计），不得被解释为 APPROVE 或 REJECT。
 */
public record ExportApprovalDecisionCommand(long jobId, Verdict verdict, String approvalFingerprint) {

  public ExportApprovalDecisionCommand {
    if (verdict == null)
      throw new IllegalArgumentException("verdict 必须显式为 APPROVE 或 REJECT，空方向不接受");
  }

  /** 裁决方向；approve/reject 是两个不同操作，不由状态推导。 */
  public enum Verdict {
    APPROVE,
    REJECT
  }
}
