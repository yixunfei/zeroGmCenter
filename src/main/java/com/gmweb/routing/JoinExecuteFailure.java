package com.gmweb.routing;

import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinRejection.Code;
import java.util.List;

/**
 * Stable, all-or-nothing failure of the bounded-join execution slice
 * (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §3.1/§5.2/§5.4).
 *
 * <p>Only the execution-stage rows of the accepted code table exist here; the planning-stage codes stay in
 * {@link JoinRejection} and the describe-stage codes in {@link JoinDescribeFailure}. Codes and their fixed messages are
 * copied verbatim from design R3 §5.4, so a failure that leaves this service carries a code and a message and never an
 * exception text, SQL, a physical object, a namespace, a filter value, a key value or a credential. The cause of an
 * ordinary failure is attached for triage only.</p>
 *
 * <p>This record has <em>no</em> row accessor at all, by construction rather than by convention: a failed or cancelled
 * execution cannot carry a partial row set out of this slice, so the one-shot response protocol of design R3 §1.4 is a
 * property of the type and not of a caller that remembers to drop the rows.</p>
 *
 * <p>Every count on this record is the real fact of the attempt: a dispatched row query that then failed is one, a side
 * refused before its lease is zero, a row that pushed a side over its scan cap is still counted, and both sides' call
 * facts are cumulative across the whole execution - the describe calls this slice inherited are never rewritten to
 * zero because the build or probe stage failed later.</p>
 */
public class JoinExecuteFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** Plan terminal state of design R3 §3.1; an execution-stage refusal is never {@code COMPLETED}. */
  public enum State { REJECTED, FAILED, CANCELLED }

  /**
   * Execution-stage stable codes (design R3 §5.4, {@code opening}/{@code read}/{@code commit}/终态 rows plus the two
   * shared boundary codes). The four codes that are structurally impossible at execution time - the request-shape,
   * authorization, resolution and duplicate-source planning rows - are deliberately absent.
   */
  public enum Code {
    CANCELLED("JOIN_CANCELLED", "关联查询已取消", State.CANCELLED),
    TIMEOUT("JOIN_TIMEOUT", "关联查询超过时间上限", State.FAILED),
    BUDGET("JOIN_BUDGET", "关联查询达到预算，请缩小范围", State.FAILED),
    REBINDED("JOIN_REBINDED", "查询依赖的绑定或版本已变更，请重新校验保存后运行", State.FAILED),
    REVOKED("JOIN_REVOKED", "关联两侧的读取授权已撤销", State.FAILED),
    INPUT_INCOMPLETE("JOIN_INPUT_INCOMPLETE", "关联输入不完整：未能证明读取到全部数据", State.FAILED),
    SOURCE_FAILED("JOIN_SOURCE_FAILED", "其中一侧读取失败，结果不完整", State.FAILED),
    SCHEMA_DRIFT("JOIN_SCHEMA_DRIFT", "查询依赖的物理结构已变化，结果不完整", State.FAILED),
    CURSOR_UNSUPPORTED("JOIN_CURSOR_UNSUPPORTED", "该侧数据源不支持关联执行所需的验证游标", State.FAILED),
    CONTRACT_MISMATCH("JOIN_CONTRACT_MISMATCH", "两侧键不能按同一契约关联", State.FAILED);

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

  /**
   * One terminal code per overlapped fact (design R3 §5.2): caller cancellation above a crossed deadline, the deadline
   * above the byte budget, the budget above a revocation or re-bind, those above an incomplete input, and the ordinary
   * failures last. A fact the candidate already is never downgraded.
   */
  public static Code adjudicate(Code candidate, boolean cancelled, boolean deadlineCrossed) {
    if (cancelled && rank(candidate) < rank(Code.CANCELLED)) return Code.CANCELLED;
    if (deadlineCrossed && rank(candidate) < rank(Code.TIMEOUT)) return Code.TIMEOUT;
    return candidate;
  }

  private static int rank(Code code) {
    return switch (code) {
      case CANCELLED -> 6;
      case TIMEOUT -> 5;
      case BUDGET -> 4;
      case REBINDED, REVOKED -> 3;
      case INPUT_INCOMPLETE -> 2;
      default -> 0;
    };
  }

  /**
   * Strict §5.2 priority between two overlapped facts: true only when {@code first} outranks {@code second}, so an
   * equal-rank candidate keeps its own side and stage and a lower-rank fact never overwrites a higher-rank one.
   */
  static boolean outranks(Code first, Code second) {
    return rank(first) > rank(second);
  }

  private final Code reason;
  private final String joinId;
  private final Side failedSide;
  private final String stage;
  private final Facts facts;

  public JoinExecuteFailure(Code reason, String joinId, Side failedSide, String stage, Facts facts, Throwable cause) {
    super(reason.message());
    this.reason = reason;
    this.joinId = joinId;
    this.failedSide = failedSide;
    this.stage = stage;
    this.facts = facts;
    if (cause != null) initCause(cause);
  }

  public static JoinExecuteFailure of(Code reason, String joinId, Side failedSide, String stage, Facts facts,
      Throwable cause) {
    return new JoinExecuteFailure(reason, joinId, failedSide, stage, facts, cause);
  }

  public Code reason() { return reason; }
  public String code() { return reason.code(); }
  public String joinId() { return joinId; }
  public State state() { return reason.state(); }
  /** The side the failure belongs to, or {@code null} when it belongs to no single side. */
  public Side failedSide() { return failedSide; }
  public String failedSideText() { return failedSide == null ? JoinRejection.NO_SIDE : failedSide.name(); }
  /** The execution stage the failure was raised in: {@code execute}, {@code open}, {@code build}, {@code probe} or
   * {@code terminal}. It travels with the code so a reviewer can tell an opening refusal from a read-time one. */
  public String stage() { return stage; }
  public Facts facts() { return facts; }

  /** The one side's own call facts of an execution attempt. */
  public record SideFacts(Side side, String sideStatus, int leaseAttempts, int dispatches, int rowQueries, long scannedRows) {}

  /**
   * The cumulative plan-level facts of one execution: the join identity and both caller-stated saved-query identities,
   * the describe calls this slice inherited, both sides' execution call facts, the two scan counters, the two output
   * counters and the per-side statuses. The audit summary is built from exactly these numbers, so a scan row that
   * already happened is never erased by a later failure - and the summary stays restricted: identities, codes and
   * counters only, never a physical name, a value or a row.
   */
  public record Facts(String joinId, long leftQuestion, long leftVersion, long rightQuestion, long rightVersion,
      int fieldsCalls, int leaseAttempts, int dispatches, int rowQueries, long scannedBuildRows, long scannedProbeRows,
      long outputRows, long outputBytes, List<SideFacts> sides) {
    public Facts {
      sides = List.copyOf(sides);
    }

    public SideFacts side(Side side) {
      for (SideFacts facts : sides) if (facts.side() == side) return facts;
      return null;
    }
  }

  /** Side vocabulary of design R3 §3.1 for the execution stages. */
  public static final String SIDE_AUTHORIZED = "AUTHORIZED";
  public static final String SIDE_DESCRIBED = JoinDescribeResult.SIDE_DESCRIBED;
  public static final String SIDE_OPEN = "OPEN";
  public static final String SIDE_READING = "READING";
  public static final String SIDE_EXHAUSTED = "EXHAUSTED";
  public static final String SIDE_FAILED = "FAILED";
  public static final String SIDE_CANCELLED = "CANCELLED";
  /** The stage a side is in when it never entered the execution body (design R3 §3.1 {@code NOT_RUN}). */
  public static final String SIDE_NOT_RUN = JoinContract.SIDE_STATUS_NOT_RUN;

  /** Execution stage names carried by {@link JoinExecuteFailure#stage()}. */
  public static final String STAGE_EXECUTE = "execute";
  public static final String STAGE_OPEN = "open";
  public static final String STAGE_BUILD = "build";
  public static final String STAGE_PROBE = "probe";
  public static final String STAGE_TERMINAL = "terminal";
}
