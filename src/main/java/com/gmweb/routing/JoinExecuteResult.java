package com.gmweb.routing;

import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinExecuteFailure.Facts;
import com.gmweb.routing.JoinExecuteFailure.SideFacts;
import com.gmweb.routing.JoinPlan.OutputColumn;
import java.util.List;
import java.util.Map;

/**
 * The only successful result of the bounded-join execution slice
 * (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §1.4/§3.1).
 *
 * <p>{@code COMPLETED} is the single success terminal and {@code completeness=COMPLETE} is its necessary and sufficient
 * condition: both sides reached EOF, both cursors confirmed the complete read, no budget dimension crossed its cap and
 * the final all-side dependency review passed. There is deliberately no {@code partial}, no {@code BOUNDED_PREVIEW} and
 * no other restricted-success terminal: a preview whose input could not be proven complete fails with a stable code
 * instead of looking like a smaller answer.</p>
 *
 * <p>There is no {@code total} and no {@code hasMore} field, and none can be derived from this record: the number of
 * associated output rows is unknowable before the inputs are exhausted, and {@code outputRows == outputLimit} with both
 * EOF proofs in place is a complete answer, not a truncated one. Every list and every row map is an unmodifiable copy,
 * so a caller cannot reshape the delivered result after the single response was published.</p>
 *
 * <p>{@link Facts} carries the same cumulative call facts a failure would have carried, so a caller that logs the
 * successful attempt records the real lease, dispatch, row-query, scan and output counters rather than zeroes.</p>
 */
public record JoinExecuteResult(
    String joinId,
    String state,
    JoinType joinType,
    int outputLimit,
    List<OutputColumn> columns,
    List<Map<String, Object>> rows,
    long outputRows,
    long outputBytes,
    long scannedBuildRows,
    long scannedProbeRows,
    String completeness,
    boolean exportable,
    Facts facts) {

  /** The one successful plan terminal of design R3 §3.1. */
  public static final String STATE_COMPLETED = "COMPLETED";
  /** The only successful completeness value; the enum has no other member in this slice. */
  public static final String COMPLETE = "COMPLETE";
  /** This slice never delivers a downloadable or dashboard-grade artifact (design R3 §1.4). */
  public static final boolean NOT_EXPORTABLE = false;

  public JoinExecuteResult {
    columns = List.copyOf(columns);
    rows = List.copyOf(rows);
  }

  public int columnCount() { return columns.size(); }

  /** The two sides' own statuses, in {@code LEFT, RIGHT} order, exactly as the terminal audit recorded them. */
  public List<SideFacts> sides() { return facts.sides(); }
}
