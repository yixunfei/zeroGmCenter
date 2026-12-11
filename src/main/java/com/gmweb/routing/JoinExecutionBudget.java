package com.gmweb.routing;

import com.gmweb.routing.JoinPlan.BudgetSpec;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded accounting of one bounded-join execution (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §2.2/§3.4).
 *
 * <p>Six independent pools, none of them resettable and none of them able to borrow from another: the build side's
 * scanned rows and bytes, the probe side's scanned rows and bytes, and the plan's output rows and output bytes. The
 * caller's {@code outputLimit} is a hard output ceiling, not a page size, so the {@code outputLimit+1}-th candidate
 * output row fails instead of becoming a next page.</p>
 *
 * <p>Every dimension has the same exact-fit semantics as the accepted multi-target read budget: reaching the cap is
 * admitted, one more row or one more byte fails. A row is charged <em>before</em> it is used and before the dimension
 * is judged, so a row that pushes a side over its cap is still counted as scanned. The shared deadline and the caller
 * cancellation flag are the accepted {@link MultiTargetDescribeBudget} port, so cancellation outranks a crossed
 * deadline and neither is a byte-budget fact.</p>
 */
final class JoinExecutionBudget {
  /** The conservative initial ceilings of design R3 §3.4, frozen into the plan rather than guessed per request. */
  static final long BUILD_ROWS = JoinPlan.BudgetSpec.BUILD_ROWS;
  static final long PROBE_ROWS = JoinPlan.BudgetSpec.PROBE_ROWS;

  private final MultiTargetDescribeBudget shared;
  private final long buildRowsCap;
  private final long buildBytesCap;
  private final long probeRowsCap;
  private final long probeBytesCap;
  private final long outputRowsCap;
  private final long outputBytesCap;
  private long buildRows;
  private long buildBytes;
  private long probeRows;
  private long probeBytes;
  private long outputRows;
  private long outputBytes;

  JoinExecutionBudget(MultiTargetDescribeBudget shared, BudgetSpec spec) {
    if (shared == null || spec == null) throw new IllegalArgumentException("共享预算与计划预算规格都必须存在");
    if (spec.buildRows() < 1 || spec.buildBytes() < 1 || spec.probeRows() < 1 || spec.probeBytes() < 1
        || spec.outputRows() < 1 || spec.outputBytes() < 1) {
      throw new IllegalArgumentException("关联执行预算规格必须为正");
    }
    this.shared = shared;
    this.buildRowsCap = spec.buildRows();
    this.buildBytesCap = spec.buildBytes();
    this.probeRowsCap = spec.probeRows();
    this.probeBytesCap = spec.probeBytes();
    this.outputRowsCap = spec.outputRows();
    this.outputBytesCap = spec.outputBytes();
  }

  /**
   * One shared deadline and one cancellation flag for the whole execution, built from the smaller of both frozen
   * connection timeouts and the caller's window. Building it reads no configuration, so it cannot itself drift.
   */
  static MultiTargetDescribeBudget shared(Duration window, int leftTimeoutSeconds, int rightTimeoutSeconds, int bytePool,
      AtomicBoolean cancelled) {
    long ceiling = Math.min(leftTimeoutSeconds, rightTimeoutSeconds);
    if (ceiling <= 0L) throw new IllegalArgumentException("连接超时必须为正");
    Duration cap = Duration.ofSeconds(ceiling);
    Duration shared = window == null ? cap : (window.compareTo(cap) <= 0 ? window : cap);
    return new MultiTargetDescribeBudget(shared, bytePool, cancelled);
  }

  /** Pre/post-call gate: caller cancellation outranks a crossed shared deadline. */
  void check() { shared.check(); }

  boolean cancelled() { return shared.cancelled(); }

  boolean deadlineCrossed() { return shared.deadlineCrossed(); }

  long buildRows() { return buildRows; }

  long buildBytes() { return buildBytes; }

  long probeRows() { return probeRows; }

  long probeBytes() { return probeBytes; }

  long outputRows() { return outputRows; }

  long outputBytes() { return outputBytes; }

  long outputRowLimit() { return outputRowsCap; }

  /**
   * Whether the plan-level output window is already exactly full. Exactly reaching {@code outputLimit} is admitted and
   * is not a failure; the next <em>candidate</em> output row is what fails, which is why the caller asks this question
   * before it serializes or charges anything.
   */
  boolean outputFull() { return outputRows >= outputRowsCap; }

  /**
   * Charges one build-side row as scanned. The fact is written first and the caller then asks {@link #buildRowsOver};
   * a row that is really the {@code BUILD_ROWS+1}-th never disappears from the scan count.
   */
  void chargeBuildRow() { buildRows++; }

  /** Charges the build side's normalized row bytes plus that row's encoded key bytes (design R3 §3.4). */
  void chargeBuildBytes(long bytes) { buildBytes += bytes; }

  /** Charges one probe-side row as scanned, including the rows read after the output window is already full. */
  void chargeProbeRow() { probeRows++; }

  /** Charges the probe side's normalized row bytes, charged before the row may be matched. */
  void chargeProbeBytes(long bytes) { probeBytes += bytes; }

  /** Whether charging {@code bytes} more output bytes would cross the output byte ceiling. */
  boolean exceedsOutputBytes(long bytes) { return outputBytes > outputBytesCap - bytes; }

  /** Commits one already-admitted output row with its final serialized size. */
  void chargeOutputRow(long bytes) { outputRows++; outputBytes += bytes; }

  boolean buildRowsOver() { return buildRows > buildRowsCap; }

  boolean buildBytesOver() { return buildBytes > buildBytesCap; }

  boolean probeRowsOver() { return probeRows > probeRowsCap; }

  boolean probeBytesOver() { return probeBytes > probeBytesCap; }
}
