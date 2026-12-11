package com.gmweb.queryexecution.approval.decision;

/**
 * 审批裁决请求字段错误（R3 §2.2/§2.5）：由控制器在任何数据库访问前抛出。
 *
 * <p>REQUIRED = body 缺失/JSON null/字段缺失或 null；INVALID = 空串、全空白、内部/外围
 * 空白、长度不是 64、非 hex 或 0x 前缀。异常只携带固定消息，不携带请求值；details 供
 * 人类阅读，fieldMessage 是 R3 约定的字段级受控描述。
 */
public class ApprovalDecisionRequestException extends RuntimeException {

  private final Kind kind;
  private final String fieldMessage;

  public ApprovalDecisionRequestException(Kind kind, String message, String fieldMessage) {
    super(message);
    this.kind = kind;
    this.fieldMessage = fieldMessage;
  }

  public Kind kind() {
    return kind;
  }

  public String fieldMessage() {
    return fieldMessage;
  }

  public enum Kind {
    REQUIRED,
    INVALID
  }
}
