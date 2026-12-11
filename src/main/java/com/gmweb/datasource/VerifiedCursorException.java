package com.gmweb.datasource;

/**
 * H05-VERIFIED-CURSOR-IMPLEMENTATION: typed connector-layer failure of the verified multi-target
 * cursor (design H05 r6 §1.2/§4). The message is always the fixed sanitized sentence of its
 * reason — never SQL text, physical object/field names, values or credentials. The underlying
 * cause is kept for the future scheduler layer to log, not to display. The dispatch fact lets
 * that layer separate a failure before {@code executeQuery} (0 row queries) from one after it
 * (1) instead of assuming a dispatch from the mere fact that the method was called.
 */
public class VerifiedCursorException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** Capability boundary of the connector; no fallback to openCursor or read exists. */
    UNSUPPORTED("此数据源不支持多目标证据校验游标"),
    /** Frozen evidence shape or request kind is invalid; rejected before any external call. */
    INVALID_REQUEST("多目标读取请求证据不完整或不一致"),
    /** The actual result descriptor differs from the frozen expectedResultFields (design §4 E8). */
    SCHEMA_DRIFT("目标物理结构已变化，结果不完整"),
    /** Opening failed before the row query was dispatched (compile, connection or prepare; E7a/E7b). */
    OPEN_FAILED("其中一个目标读取失败，结果不完整"),
    /** {@code executeQuery} was dispatched and then failed before delivery (E7c). */
    DISPATCH_FAILED("其中一个目标读取失败，结果不完整");

    private final String message;

    Reason(String message) { this.message = message; }
    public String message() { return message; }
  }

  private final Reason reason;
  private final boolean rowQueryDispatched;

  public VerifiedCursorException(Reason reason, boolean rowQueryDispatched) {
    super(reason.message());
    this.reason = reason;
    this.rowQueryDispatched = rowQueryDispatched;
  }

  public VerifiedCursorException(Reason reason, boolean rowQueryDispatched, Throwable cause) {
    super(reason.message(), cause);
    this.reason = reason;
    this.rowQueryDispatched = rowQueryDispatched;
  }

  /**
   * Stable code for the drift case only (design §4); every other reason is mapped to its plan
   * code by the future scheduler layer, keeping this connector exception free of routing types.
   */
  public String code() { return reason == Reason.SCHEMA_DRIFT ? "MULTI_TARGET_SCHEMA_DRIFT" : null; }

  public Reason reason() { return reason; }

  /** True exactly when {@code executeQuery} was already called during this open attempt. */
  public boolean rowQueryDispatched() { return rowQueryDispatched; }
}
