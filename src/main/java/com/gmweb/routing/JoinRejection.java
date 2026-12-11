package com.gmweb.routing;

import com.gmweb.routing.JoinContract.Side;

/**
 * H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION (R1): stable, all-or-nothing rejection of a join plan build.
 *
 * <p>Only the planning-stage codes of the accepted design R3 §5.4 exist here; the execution-stage codes
 * (budget, timeout, cancellation, source failure, schema drift, revocation, input incompleteness) belong to the
 * executor slice and are deliberately absent. Codes and the fixed caller-visible messages are copied verbatim from
 * the design table, so a rejection never carries an exception text, SQL, a physical object, a namespace, a filter
 * value, a credential or any detail of a query the caller may not read - only {@link #code()} and
 * {@link #message()} may leave the service.</p>
 */
public class JoinRejection extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Planning-stage stable codes (design R3 §5.4, {@code request} through {@code plan} rows). */
  public enum Code {
    REQUEST_INVALID("JOIN_REQUEST_INVALID", "关联查询请求不完整或超出限制"),
    FORBIDDEN("JOIN_FORBIDDEN", "当前账号没有关联两侧的读取授权"),
    NOT_FOUND("JOIN_NOT_FOUND", "所选查询或数据范围不存在或未启用"),
    AMBIGUOUS("JOIN_AMBIGUOUS", "所选范围存在歧义，已阻止读取"),
    REBINDED("JOIN_REBINDED", "查询依赖的绑定或版本已变更，请重新校验保存后运行"),
    DUPLICATE_SOURCE("JOIN_DUPLICATE_SOURCE", "两侧解析到同一数据范围，已阻止读取"),
    COLUMN_COLLISION("JOIN_COLUMN_COLLISION", "关联输出列名冲突，已阻止读取"),
    CONTRACT_MISMATCH("JOIN_CONTRACT_MISMATCH", "两侧键不能按同一契约关联"),
    CURSOR_UNSUPPORTED("JOIN_CURSOR_UNSUPPORTED", "该侧数据源不支持关联执行所需的验证游标");

    private final String code;
    private final String message;

    Code(String code, String message) { this.code = code; this.message = message; }

    public String code() { return code; }
    public String message() { return message; }
  }

  /** Fixed audit text for a rejection that belongs to no single side (request shape, entry permission). */
  public static final String NO_SIDE = "none";

  private final Code reason;
  private final String joinId;
  private final Side failedSide;

  public JoinRejection(Code reason, String joinId, Side failedSide) {
    super(reason.message());
    this.reason = reason;
    this.joinId = joinId;
    this.failedSide = failedSide;
  }

  public static JoinRejection of(Code reason, String joinId, Side failedSide) {
    return new JoinRejection(reason, joinId, failedSide);
  }

  public Code reason() { return reason; }
  public String code() { return reason.code(); }
  public String joinId() { return joinId; }
  /** The side the refusal belongs to, or {@code null} when the request shape or the entry gate failed. */
  public Side failedSide() { return failedSide; }
  public String failedSideText() { return failedSide == null ? NO_SIDE : failedSide.name(); }
}
