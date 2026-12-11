package com.gmweb.routing;

/**
 * H05-MULTI-TARGET-READ-PLAN-IMPLEMENTATION (R1): stable, all-or-nothing rejection of a multi-target plan build.
 *
 * <p>Codes, stages and the fixed caller-visible messages come from the accepted design
 * {@code docs/handoff/designs/H05-MULTI-TARGET-READ-DESIGN-r6.md} §4. A rejection never carries physical object
 * names, SQL text, credentials or field values: only {@link #code()} and {@link #message()} may leave the service.</p>
 */
public class MultiTargetRejection extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Stable codes. Plan codes stay E1-E3; describe adds budget, deadline and cancellation (design §4). */
  public enum Code {
    REQUEST_INVALID("MULTI_TARGET_REQUEST_INVALID", "多目标请求不完整或超出上限"),
    FORBIDDEN("MULTI_TARGET_FORBIDDEN", "当前账号没有所选目标的读取授权"),
    NOT_FOUND("MULTI_TARGET_NOT_FOUND", "所选目标不存在或未启用"),
    AMBIGUOUS("MULTI_TARGET_AMBIGUOUS", "所选范围存在歧义，已阻止读取"),
    DUPLICATE_SOURCE("MULTI_TARGET_DUPLICATE_SOURCE", "所选目标重复扫描同一数据范围"),
    CONTRACT_MISMATCH("MULTI_TARGET_CONTRACT_MISMATCH", "所选目标不能按同一契约读取"),
    /**
     * ORDERED needs a per-target PRIMARY KEY or UNIQUE constraint whose column set exactly equals the registered
     * stable key's physical column set and whose every member is NOT NULL (design §3.2, ORDER-01). Missing evidence,
     * a connector without that evidence, a prefix/subset/superset constraint or a nullable member rejects here.
     */
    STABLE_KEY_NOT_UNIQUE("MULTI_TARGET_STABLE_KEY_NOT_UNIQUE", "所选目标不能证明稳定键唯一，已阻止排序读取"),
    REBINDED("MULTI_TARGET_REBINDED", "目标绑定或权限已变更，请重新选择"),
    /** Describe budget or shared deadline. Terminal state is FAILED, unless cancellation was already set. */
    BUDGET("MULTI_TARGET_BUDGET", "多目标读取达到预算，请缩小范围"),
    TIMEOUT("MULTI_TARGET_TIMEOUT", "多目标读取超过时间上限"),
    /** Caller cancellation outranks a crossed deadline and a byte-budget failure. */
    CANCELLED("MULTI_TARGET_CANCELLED", "多目标读取已取消"),
    /**
     * Execution slice (H05-MULTI-TARGET-READ-EXECUTION): one target's verified row query failed; the whole plan is
     * FAILED and nothing exportable is returned (design §4 source failure).
     */
    SOURCE_FAILED("MULTI_TARGET_SOURCE_FAILED", "其中一个目标读取失败，结果不完整"),
    /** The verified cursor saw a physical result shape that no longer matches the frozen describe evidence. */
    SCHEMA_DRIFT("MULTI_TARGET_SCHEMA_DRIFT", "目标物理结构已变化，结果不完整"),
    /** The read authorisation of a required target was revoked between describe and the row read. */
    REVOKED("MULTI_TARGET_REVOKED", "所选目标的读取授权已撤销"),
    /**
     * H05-MULTI-TARGET-READ-CONTINUATION (R1): the presented continuation pointer does not name one live page of
     * the same planId in its exact sequence position - unknown token, a replayed or skipped page, a foreign caller,
     * a plan that already ended or a page read that is already running. The rejection is the whole answer: the
     * caller retries its page sequence, the delivered pages are not retracted and no lease or row query runs.
     */
    CONTINUATION_INVALID("MULTI_TARGET_CONTINUATION_INVALID", "多目标连续预览计划不存在、已结束或页序无效");

    private final String code;
    private final String message;

    Code(String code, String message) { this.code = code; this.message = message; }

    public String code() { return code; }
    public String message() { return message; }
  }

  /** Sentinel for rejections that are not attributable to a single target (request shape, dataset, entry permission). */
  public static final int NO_TARGET_ORDINAL = -1;

  private final Code reason;
  private final String planId;
  private final int targetCount;
  private final int failedOrdinal;

  public MultiTargetRejection(Code reason, String planId, int targetCount, int failedOrdinal) {
    super(reason.message());
    this.reason = reason;
    this.planId = planId;
    this.targetCount = Math.max(targetCount, 0);
    this.failedOrdinal = failedOrdinal;
  }

  public static MultiTargetRejection of(Code reason, String planId, int targetCount, int failedOrdinal) {
    return new MultiTargetRejection(reason, planId, targetCount, failedOrdinal);
  }

  public Code reason() { return reason; }
  public String code() { return reason.code(); }
  public String planId() { return planId; }
  public int targetCount() { return targetCount; }
  public int failedOrdinal() { return failedOrdinal; }
}
