package com.gmweb.routing;

import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinDescribeResult.SideEvidence;
import java.util.List;

/**
 * Stable, all-or-nothing failure of the bounded-join describe stage
 * (H06-BOUNDED-JOIN-DESCRIBE-IMPLEMENTATION R1, design R3 §3.1/§5.2/§5.4).
 *
 * <p>Only the describe-stage rows of the accepted code table exist here. The codes and their fixed messages are copied
 * verbatim from design R3 §5.4, so a failure that leaves this service carries a code and a message and never an
 * exception text, a SQL statement, a physical column, a namespace, a filter value, a key value or a credential. The
 * cause of an ordinary failure is attached for diagnosis only; it is never part of the caller-visible message.</p>
 *
 * <p>Every count on this record is the real fact of the attempt, not a rounded or optimistic one: a {@code fields} call
 * that was made and failed still counts one, a side refused before its call counts zero, and {@code rowQueries} is the
 * real {@code 0} because this stage never opens a cursor. That is what lets a later executor write one truthful
 * terminal audit - a describe-time refusal is {@code REJECTED} with {@code fields=1}, never "zero external calls" -
 * without re-deriving anything from call counts.</p>
 */
public class JoinDescribeFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Plan terminal state of design R3 §3.1/§5.2; a describe-time refusal is {@code REJECTED}, not {@code FAILED}. */
  public enum State { REJECTED, FAILED, CANCELLED }

  /**
   * Describe-stage stable codes (design R3 §5.4, {@code describe} rows plus the two shared boundary codes). The
   * planning-stage codes of {@link JoinRejection.Code} are untouched: a describe failure is never reported through the
   * planning rejection of a request that was already accepted.
   */
  public enum Code {
    CANCELLED("JOIN_CANCELLED", "关联查询已取消", State.CANCELLED),
    TIMEOUT("JOIN_TIMEOUT", "关联查询超过时间上限", State.FAILED),
    BUDGET("JOIN_BUDGET", "关联查询达到预算，请缩小范围", State.FAILED),
    REBINDED("JOIN_REBINDED", "查询依赖的绑定或版本已变更，请重新校验保存后运行", State.FAILED),
    REVOKED("JOIN_REVOKED", "关联两侧的读取授权已撤销", State.FAILED),
    SOURCE_FAILED("JOIN_SOURCE_FAILED", "其中一侧读取失败，结果不完整", State.FAILED),
    CONTRACT_MISMATCH("JOIN_CONTRACT_MISMATCH", "两侧键不能按同一契约关联", State.REJECTED);

    private final String code;
    private final String message;
    private final State state;

    Code(String code, String message, State state) {
      this.code = code;
      this.message = message;
      this.state = state;
    }

    public String code() { return code; }
    public String message() { return message; }
    /** The plan terminal state this code produces, fixed by the design table rather than by the failure site. */
    public State state() { return state; }
  }

  private final Code reason;
  private final String joinId;
  private final Side failedSide;
  private final int fieldsCalls;
  private final int leaseAttempts;
  private final int rowQueries;
  private final int usedBytes;
  private final List<SideEvidence> sides;

  public JoinDescribeFailure(Code reason, String joinId, Side failedSide, int fieldsCalls, int leaseAttempts,
      int rowQueries, int usedBytes, List<SideEvidence> sides, Throwable cause) {
    super(reason.message());
    this.reason = reason;
    this.joinId = joinId;
    this.failedSide = failedSide;
    this.fieldsCalls = fieldsCalls;
    this.leaseAttempts = leaseAttempts;
    this.rowQueries = rowQueries;
    this.usedBytes = usedBytes;
    this.sides = List.copyOf(sides);
    if (cause != null) initCause(cause);
  }

  public static JoinDescribeFailure of(Code reason, String joinId, Side failedSide, int fieldsCalls,
      int leaseAttempts, int rowQueries, int usedBytes, List<SideEvidence> sides, Throwable cause) {
    return new JoinDescribeFailure(reason, joinId, failedSide, fieldsCalls, leaseAttempts, rowQueries, usedBytes, sides,
        cause);
  }

  public Code reason() { return reason; }
  public String code() { return reason.code(); }
  public String joinId() { return joinId; }
  public State state() { return reason.state(); }
  /** The side the failure belongs to, or {@code null} when it belongs to no single side. */
  public Side failedSide() { return failedSide; }
  public String failedSideText() { return failedSide == null ? JoinRejection.NO_SIDE : failedSide.name(); }
  public int fieldsCalls() { return fieldsCalls; }
  public int leaseAttempts() { return leaseAttempts; }
  public int rowQueries() { return rowQueries; }
  public int usedBytes() { return usedBytes; }
  /** Per-side evidence in {@code LEFT, RIGHT} order; a side that never entered describe stays {@code NOT_RUN}. */
  public List<SideEvidence> sides() { return sides; }

  public SideEvidence side(Side side) {
    for (SideEvidence evidence : sides) if (evidence.side() == side) return evidence;
    return null;
  }
}
