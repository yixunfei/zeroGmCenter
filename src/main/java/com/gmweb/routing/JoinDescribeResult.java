package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.JoinContract.Side;
import java.time.Instant;
import java.util.List;

/**
 * Immutable result of the bounded-join describe stage
 * (H06-BOUNDED-JOIN-DESCRIBE-IMPLEMENTATION R1, design R3 §1.3 physical 段 / §3.1 / §3.2 / §3.4 / §4).
 *
 * <p>This is metadata a later execution stage consumes, not a preview and not a result: it holds no row, no cursor,
 * no lease and no {@code COMPLETE} claim. The plan state it names is {@link #STATE_DESCRIBING}, the non-terminal state
 * of the accepted state machine; a successful describe says that both sides spent exactly one {@code fields} call and
 * that the join keys are physically comparable, and nothing more. No caller-facing projection exists for this slice:
 * the evidence stays inside the service, and the restricted audit summary of a later executor must carry only the
 * counters of this record, never a physical column, an object or a namespace.</p>
 *
 * <p>Every list is unmodifiable and every member is immutable, so nothing that a later stage, a test or a repository
 * row holds can change the evidence after the fact. {@code rowQueries} is the real {@code 0} of a stage that never
 * opened a cursor: it is a fact, not an omission, and the failure records of {@link JoinDescribeFailure} carry the same
 * counter so a describe-time refusal can never be reported as "zero external calls".</p>
 */
public record JoinDescribeResult(
    String joinId,
    String state,
    SideEvidence left,
    SideEvidence right,
    int fieldsCalls,
    int leaseAttempts,
    int rowQueries,
    int usedBytes) {

  /**
   * The describe stage of the accepted state machine (design R3 §3.1). It is not a terminal state: the plan leaves it
   * for the build stage, which this slice does not implement and does not claim.
   */
  public static final String STATE_DESCRIBING = "DESCRIBING";
  /** Side vocabulary of design R3 §3.1: this side really called {@code fields} and its evidence was admitted. */
  public static final String SIDE_DESCRIBED = "DESCRIBED";
  /** Side vocabulary of design R3 §3.1: this side's describe attempt failed after it had started. */
  public static final String SIDE_FAILED = "FAILED";
  /** Side vocabulary of design R3 §3.1: this side's describe attempt was cancelled. */
  public static final String SIDE_CANCELLED = "CANCELLED";

  public JoinDescribeResult {
    if (left == null || right == null) throw new IllegalArgumentException("两侧描述证据都必须存在");
  }

  public SideEvidence side(Side side) { return side == Side.LEFT ? left : right; }

  /**
   * One key position of one side, frozen from what the single {@code fields} call really returned.
   *
   * <p>{@code logicalName} is the saved query's registered field and {@code physicalName} the single column its frozen
   * binding maps it to; both identities are kept because the encoder of a later stage needs the pair and this stage
   * must be able to prove that it compared the very column the frozen query selects. {@code logicalType} comes from
   * the version-verified dataset registration, {@code physicalType} and {@code nativeType} from the live describe
   * evidence: a pair that disagrees is refused here instead of being compared across sides. {@code nullable} is
   * evidence, not a gate - a nullable key column simply never matches a null key value. {@code resultColumn} is true
   * only for a column that really appears in this side's SELECT output.</p>
   */
  public record KeyEvidence(int position, String logicalName, String physicalName, ValueType logicalType,
      ValueType physicalType, String nativeType, boolean nullable, boolean resultColumn) {}

  /**
   * One side after describe, including the call facts of a side whose call failed. {@code leaseAttempts} counts the
   * lease acquisitions this slice really attempted for the side, {@code describedColumns} the number of field entries
   * the single call returned, and {@code connectionVersion} the configuration version that was read live - the same
   * read the dependency review compared against the frozen plan, never a remembered value.
   *
   * <p>{@code columns} is that single call's complete, immutable return in the order the connector produced it. It is
   * frozen here so a later execution stage can hand the verified cursor exactly the evidence the connector really
   * observed - the compile columns it needs and, in the frozen projection order, the expected result columns - without
   * spending a second {@code fields} call, without re-reading metadata and without inventing a descriptor the source
   * never reported. Only the key positions of this list are compared across the two sides; the rest are compile-only
   * evidence, exactly as the accepted describe contract already decided.</p>
   */
  public record SideEvidence(Side side, String sideStatus, int fieldsCalls, int leaseAttempts, int rowQueries,
      int describedColumns, long connectionVersion, Instant describedAt, List<KeyEvidence> keys, List<Field> columns) {
    public SideEvidence {
      keys = List.copyOf(keys);
      columns = List.copyOf(columns);
    }

    public KeyEvidence keyAt(int position) { return keys.get(position); }
  }
}
