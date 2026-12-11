package com.gmweb.routing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Request shape and static constants of the bounded-join planning slice
 * (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1.1/§1.4/§3.4).
 *
 * <p>The request is deliberately isolated from the accepted single-target {@link RoutingContract.PreviewRequest}
 * and from {@link MultiTargetContract.MultiTargetReadRequest}: the two read entrances never accept each other's
 * fields. Structurally, a join request can only name two <em>saved dataset queries</em> by id and row version plus
 * logical key fields - there is no field for SQL text, a physical object, a namespace, a connection id, a route or
 * binding id, an aggregation, a sort, a filter or a third input, and the server never derives a physical target from
 * a request, a zone, a region, a channel or a dataset name. A caller therefore cannot smuggle a target, a
 * supplemental target or a physical predicate into the join chain, and no unknown request field is silently
 * dropped to get around that isolation.</p>
 *
 * <p>{@link JoinType} is matched case sensitively: only the exact spellings {@code INNER} and {@code LEFT} are
 * legal, so {@code inner}, {@code Left} or {@code full} are request-shape rejections, never a case-normalised
 * default.</p>
 */
public final class JoinContract {
  private JoinContract() {}

  /** A composite key is 1..3 logical fields per side; order is fixed by the request and never sorted. */
  public static final int MIN_KEY_FIELDS = 1;
  public static final int MAX_KEY_FIELDS = 3;
  /** {@code outputLimit} reuses the accepted multi-target output ceiling (design §1.1). */
  public static final int MIN_OUTPUT_LIMIT = MultiTargetContract.MIN_LIMIT;
  public static final int MAX_OUTPUT_LIMIT = MultiTargetContract.MAX_LIMIT;
  /** Fixed, non-configurable right-side output identity prefix (design §1.4). */
  public static final String RIGHT_PREFIX = "right.";
  /** A successful build is logically planned: it is never COMPLETE and carries no row (design §3.1). */
  public static final String STATE_PLANNED = MultiTargetPlan.STATE_PLANNED;
  /** Planning never enters the execution body, so both sides stay {@code NOT_RUN} (design §3.1). */
  public static final String SIDE_STATUS_NOT_RUN = "NOT_RUN";

  /** Only equality joins of two inputs exist in this slice; RIGHT/FULL/non-equality/aggregate are out of scope. */
  public enum JoinType { INNER, LEFT }

  /** The two input roles: left is the probe side, right is the build side (design §1.1). */
  public enum Side { LEFT, RIGHT }

  /**
   * One explicit input reference. {@code questionVersion} is boxed: a missing version must be refused, never
   * silently read as the primitive default {@code 0} (design §1.1). {@code keyFields} keeps a null-tolerant
   * unmodifiable copy so a malformed entry (null or blank name, wrong count) is a stable
   * {@link JoinRejection.Code#REQUEST_INVALID} instead of an NPE from the record itself.
   */
  public record JoinInputRef(Long questionId, Long questionVersion, List<String> keyFields) {
    public JoinInputRef {
      keyFields = keyFields == null ? null : Collections.unmodifiableList(new ArrayList<>(keyFields));
    }
  }

  /** Exactly two inputs and a hard output limit; there is no target list, no page size and no continuation. */
  public record JoinRequest(JoinType joinType, JoinInputRef left, JoinInputRef right, int outputLimit) {
    public JoinInputRef input(Side side) { return side == Side.LEFT ? left : right; }
  }

  /** Output identity of one side's projection column: left keeps the logical name, right carries the prefix. */
  public static String columnIdentity(Side side, String logicalName) {
    return side == Side.RIGHT ? RIGHT_PREFIX + logicalName : logicalName;
  }
}
