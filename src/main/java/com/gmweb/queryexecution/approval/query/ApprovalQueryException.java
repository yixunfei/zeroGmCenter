package com.gmweb.queryexecution.approval.query;

/**
 * 只读查询的受控类别（R1 需求 10；R3 §2.5）。
 *
 * <p>刻意不继承 {@code IllegalArgumentException}/{@code IllegalStateException}：那两个类型已被
 * 现有全局 handler 映射成 400 VALIDATION_ERROR / 409 INVALID_STATE，会把“不存在/不适用/范围禁用/
 * 事实损坏”冒充成错误的语义。本片只定义类型，不注册任何 HTTP 映射或 advice。
 *
 * <p>消息只含类别语义，不含行内事实、过滤值、{@code specJson} 片段或异常堆栈。
 */
public class ApprovalQueryException extends RuntimeException {

  private final Reason reason;

  public ApprovalQueryException(Reason reason, String message) {
    super(message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }

  /** 契约语义：NOT_FOUND=404；NOT_APPLICABLE/SCOPE_DISABLED=409；FACTS_CORRUPT=500。 */
  public enum Reason {
    NOT_FOUND,
    NOT_APPLICABLE,
    SCOPE_DISABLED,
    FACTS_CORRUPT
  }
}
