package com.gmweb.routing;

/**
 * Bounded accounting of one execution preview batch (H05-MULTI-TARGET-READ-EXECUTION R2, design r6 §1.3).
 *
 * <p>Four budgets with four different owners, none of which may be reset, multiplied by the target count or enlarged
 * by a probe: the caller's plan-level <em>output row</em> limit, an independent plan-level <em>raw scan</em> budget,
 * the raw byte pool shared with the describe evidence, and an independent output byte budget. Reaching a limit is
 * admitted; one more row or one more byte fails. Probe rows are scanned rows, never output rows.</p>
 *
 * <p>The shared deadline, the caller cancellation flag and the raw byte pool come from the accepted describe core
 * ({@link MultiTargetDescribeBudget}) and are reused without any reset, so describe evidence bytes and normalized row
 * bytes stay in the same plan-level pool.</p>
 */
final class MultiTargetReadBudget {
  /** Preview output ceiling of one batch: the plan-level output byte budget (design §1.3). */
  static final int OUTPUT_BYTES = 1_000_000;

  /**
   * Plan-level raw scan budget of this endpoint: fixed at the existing single-shot preview upper limit, independent
   * of the caller's output limit and never multiplied by the target count. A request that would need one more scanned
   * row - a probe included - is refused instead of being granted an extra row.
   */
  static final int RAW_ROWS = MultiTargetContract.MAX_LIMIT;

  private final MultiTargetDescribeBudget shared;
  private final int outputRowLimit;
  private int rawRows;
  private int outputRows;
  private int outputBytes;
  private int totalOutputRows;

  MultiTargetReadBudget(MultiTargetDescribeBudget shared, int outputRowLimit) {
    if (shared == null) throw new IllegalArgumentException("shared describe budget is required");
    if (outputRowLimit < MultiTargetContract.MIN_LIMIT || outputRowLimit > MultiTargetContract.MAX_LIMIT)
      throw new IllegalArgumentException("output row limit out of range");
    this.shared = shared;
    this.outputRowLimit = outputRowLimit;
  }

  /** Pre/post-call gate: caller cancellation outranks a crossed shared deadline. */
  void check() { shared.check(); }

  boolean cancelled() { return shared.cancelled(); }

  boolean deadlineCrossed() { return shared.deadlineCrossed(); }

  int usedRawBytes() { return shared.usedBytes(); }

  /** Raw rows actually fetched from a cursor, probe rows included (audit {@code scannedRows}). */
  int rawRows() { return rawRows; }

  int outputRows() { return outputRows; }

  int outputBytes() { return outputBytes; }

  /** The caller's plan-level single-batch output limit; it is never a per-target quota. */
  int outputRowLimit() { return outputRowLimit; }

  /** Whether the plan-level output window is already full and only a probe may still be fetched. */
  boolean outputFull() { return outputRows >= outputRowLimit; }

  /** Whether one more raw row may still be fetched: exactly the scan budget is admitted, one more fails. */
  boolean canScanAnotherRow() { return rawRows < RAW_ROWS; }

  /**
   * Records one fetched row as scanned. The fact is written as soon as the cursor returned a row - before its byte
   * length is computed and before any budget decision - so a byte overflow, a serialization failure or a refused
   * output row can never erase the rows that were really scanned.
   */
  void chargeRawRow() { rawRows++; }

  /** Whether charging {@code bytes} more raw bytes would overflow the pool shared with the describe evidence. */
  boolean exceedsRawBytes(int bytes) { return shared.exceeds(bytes); }

  /** Records {@code bytes} of normalized, not yet mapped row data in the shared plan-level pool. */
  void chargeRawBytes(int bytes) { shared.charge(bytes); }

  /**
   * Charges one committed output row: only mapped, masked logical rows that actually enter the batch count. An
   * overflow is rejected by the caller before the row is added; the limit itself never moves.
   */
  void chargeOutputRow(int bytes) {
    outputRows++;
    outputBytes += bytes;
  }

  /** Whether charging {@code bytes} more output bytes would exceed the one-batch output ceiling. */
  boolean exceedsOutput(int bytes) { return outputBytes > OUTPUT_BYTES - bytes; }

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION R1: starts a new page of the same planId. Only the page-local output row
   * counter is archived into the cumulative total; the raw scan counters, the raw byte pool, the output byte
   * ceiling, the shared deadline and the cancellation flag are never reset - a next request may not enlarge any
   * limit. A one-shot execution never calls this, so its {@link #totalOutputRows()} stays {@link #outputRows()}.
   */
  void beginPage() {
    totalOutputRows += outputRows;
    outputRows = 0;
  }

  /** Every output row really committed by this planId across all its delivered pages. */
  int totalOutputRows() { return totalOutputRows + outputRows; }
}
