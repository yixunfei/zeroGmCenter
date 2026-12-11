package com.gmweb.queryexecution;

/**
 * 审批裁决内核的非法审批轴/不可达不变量（R3 §2.5/§6.2）。
 *
 * <p>只由内核在“状态组合不可能”时抛出；HTTP 决策 advice 将其映射为 500
 * {@code APPROVAL_INVARIANT}，不使用全局 {@code IllegalStateException→409} 语义，
 * 也不向客户端返回本异常消息。继承 {@link IllegalStateException} 以保留既有内核
 * 调用方的类型契约。
 */
public class ExportApprovalDecisionInvariantException extends IllegalStateException {

  public ExportApprovalDecisionInvariantException(String message) {
    super(message);
  }
}
