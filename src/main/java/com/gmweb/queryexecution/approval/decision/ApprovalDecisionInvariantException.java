package com.gmweb.queryexecution.approval.decision;

/**
 * 裁决 200 映射前的服务端不变量失败（R3 §6.2）。
 *
 * <p>只表达“成功结果的行内完整指纹不是 64 位小写 hex”等不可能状态；异常消息固定，
 * 不包含行内指纹、请求指纹、SQL、任务行值或堆栈。HTTP 层映射为 500 APPROVAL_INVARIANT。
 */
public class ApprovalDecisionInvariantException extends IllegalStateException {

  public ApprovalDecisionInvariantException() {
    super("审批裁决结果不满足服务端不变量");
  }
}
