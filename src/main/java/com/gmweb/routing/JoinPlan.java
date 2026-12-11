package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.RoutingContract.Context;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable result of a bounded-join plan build (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1.4/§3.1/§3.4/§4).
 *
 * <p>A join plan is a planning record, not a readable cursor and not a result: it holds no lease, no session, no open
 * cursor, no row state and no {@code COMPLETE} claim. The only state a build of this slice can produce is
 * {@link JoinContract#STATE_PLANNED} with both sides at {@link JoinContract#SIDE_STATUS_NOT_RUN}, because planning
 * performs zero external data-source calls. Every list and map is unmodifiable and every filter value - including
 * each element of a nested {@code IN} candidate list - is a deep copy, so neither the caller's request, the saved
 * query's definition, the resolution's enforced conditions nor a returned projection can change the plan after the
 * fact, and no mutable JPA entity is reachable from it.</p>
 *
 * <p>Only evidence that is available without a connection is frozen here: logical field types come from the dataset
 * registration, and the logical-to-physical mapping comes from the resolved binding. Physical {@code nativeType} and
 * {@code (p,s)} evidence is explicitly <em>not</em> fabricated here; it belongs to the describe stage's own immutable
 * result (design R3 §1.3).</p>
 */
public final class JoinPlan {
  private JoinPlan() {}

  /** The four configuration versions a side is pinned to; drift is compared, never silently re-bound. */
  public record FrozenVersions(long dataset, long route, long binding, long connection) {}

  /** The facts a later stage re-verifies against the live system before any external call (design R3 §5.1). */
  public record Dependency(long routeId, long bindingId, long connectionId, FrozenVersions versions,
      String policyStamp, boolean connectionEnabled) {}

  /**
   * One output column identity. Left columns keep their logical name, right columns carry the fixed
   * {@link JoinContract#RIGHT_PREFIX}; the list is left-projection order followed by right-projection order and is the
   * full list the planning-time collision check runs over (design R3 §1.4).
   */
  public record OutputColumn(String identity, Side side, String logicalName, String physicalName) {}

  /**
   * The planned budget specification. The row/byte caps are the design's conservative initial values and the output
   * row cap is the caller's hard {@code outputLimit}. The deadline is the smaller of both sides' configured
   * connection timeouts; the caller's own window is applied by the executing slice, not here.
   *
   * <p>These are the caps for the side reads. They are independent of the saved definition's {@code limit}, which only
   * means "how many rows that saved query's own preview delivered" and must never become a join input cap.</p>
   */
  public record BudgetSpec(long buildRows, long buildBytes, long probeRows, long probeBytes, long outputRows,
      long outputBytes, int deadlineSeconds) {
    public static final long BUILD_ROWS = 1_000L;
    public static final long BUILD_BYTES = 1_000_000L;
    public static final long PROBE_ROWS = 10_000L;
    public static final long PROBE_BYTES = 1_000_000L;
    public static final long OUTPUT_BYTES = 1_000_000L;

    public static BudgetSpec initial(int outputLimit, int leftTimeoutSeconds, int rightTimeoutSeconds) {
      return new BudgetSpec(BUILD_ROWS, BUILD_BYTES, PROBE_ROWS, PROBE_BYTES, outputLimit, OUTPUT_BYTES,
          Math.min(leftTimeoutSeconds, rightTimeoutSeconds));
    }
  }

  /**
   * One planned side. The logical facts (saved question identity, dataset, context, projection, key order, user
   * filters and sort) are stored beside the resolved physical facts (route/binding/connection identity and the four
   * versions, namespace/object, connector type, enforced conditions and the compiled query) so a later stage never has
   * to re-resolve or re-derive them.
   *
   * <p>{@code previewLimit} is the saved definition's own limit, frozen as stored and never rewritten. It is the
   * preview semantics of the saved query, not a truncation cap for the future complete side read: the input caps are
   * {@link BudgetSpec#probeRows()} / {@link BudgetSpec#buildRows()}. {@code physicalQuery} is the resolved read
   * request, kept verbatim (including that same limit) because the definition must not be rewritten.</p>
   */
  public record SidePlan(Side side, String sideStatus, long questionId, long questionVersion, long datasetId,
      long gameId, String datasetKey, Context context, long routeId, long bindingId, long connectionId,
      String namespace, String object, String connectionType, int timeoutSeconds, Dependency dependency,
      String policyStamp, List<String> projection, List<String> keyFields, List<String> physicalKeyColumns,
      Map<String, String> fieldMapping, List<Filter> userFilters, List<Sort> userSort, List<Filter> enforcedFilters,
      int previewLimit, ReadRequest physicalQuery) {
    public SidePlan {
      projection = List.copyOf(projection);
      keyFields = List.copyOf(keyFields);
      physicalKeyColumns = List.copyOf(physicalKeyColumns);
      fieldMapping = frozen(fieldMapping);
      userFilters = MultiTargetFilterValues.frozen(userFilters);
      userSort = List.copyOf(userSort);
      enforcedFilters = MultiTargetFilterValues.frozen(enforcedFilters);
      physicalQuery = frozen(physicalQuery);
    }

    /** Logical name of the key field at one composite-key position; order is the request's order. */
    public String keyFieldAt(int position) { return keyFields.get(position); }
  }

  /**
   * The whole plan. {@code auditDigest} is a stable digest over the restricted identity text only - never over
   * physical names, filter values, key values or SQL.
   */
  public record Plan(String joinId, String state, JoinType joinType, int outputLimit, List<OutputColumn> columns,
      BudgetSpec budget, SidePlan left, SidePlan right, String auditDigest, Instant createdAt) {
    public Plan {
      columns = List.copyOf(columns);
    }

    public SidePlan side(Side side) { return side == Side.LEFT ? left : right; }
    public int columnCount() { return columns.size(); }
  }

  /** Unmodifiable insertion-ordered copy; a caller-visible mapping never re-orders or mutates the plan's. */
  private static Map<String, String> frozen(Map<String, String> mapping) {
    return mapping == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(mapping));
  }

  /** Deeply frozen copy of the resolved read request: outer lists and every filter value are immutable copies. */
  private static ReadRequest frozen(ReadRequest query) {
    if (query == null) return null;
    return new ReadRequest(query.namespace(), query.object(), List.copyOf(query.fields()),
        MultiTargetFilterValues.frozen(query.filters()), List.copyOf(query.sort()), query.limit(),
        query.aggregation(), query.httpPagination(), query.httpOffsetPagination(), query.httpCursorPagination(),
        query.filterGroup() == null ? null : query.filterGroup().mapFilters(MultiTargetFilterValues::frozen));
  }

  /** Stable SHA-256 digest over restricted identity text (see {@link #canonicalDigestText}). */
  public static String digestOf(String canonicalText) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(canonicalText.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /**
   * Canonical restricted text hashed into {@link Plan#auditDigest()}: join identity, both saved question
   * identities, both datasets, both dependency identities with their four versions and policy stamps, the output
   * column count and the budget numbers. Physical namespace/object, enforced filter values and key values are
   * excluded on purpose.
   */
  public static String canonicalDigestText(Plan plan) {
    StringBuilder text = new StringBuilder().append("joinId=").append(plan.joinId())
        .append(";state=").append(plan.state()).append(";joinType=").append(plan.joinType())
        .append(";outputLimit=").append(plan.outputLimit()).append(";columns=").append(plan.columnCount())
        .append(";buildRows=").append(plan.budget().buildRows()).append(";buildBytes=").append(plan.budget().buildBytes())
        .append(";probeRows=").append(plan.budget().probeRows()).append(";probeBytes=").append(plan.budget().probeBytes())
        .append(";outputBytes=").append(plan.budget().outputBytes());
    text.append(sideText(plan.left()));
    text.append(sideText(plan.right()));
    return text.toString();
  }

  private static String sideText(SidePlan side) {
    return ";side=" + side.side() + ";question=" + side.questionId() + "=" + side.questionVersion()
        + ";datasetId=" + side.datasetId() + ";route=" + side.routeId() + ";binding=" + side.bindingId()
        + ";connection=" + side.connectionId() + ";versions=" + side.dependency().versions().dataset() + "."
        + side.dependency().versions().route() + "." + side.dependency().versions().binding() + "."
        + side.dependency().versions().connection() + ";policyStamp=" + side.policyStamp()
        + ";sideStatus=" + side.sideStatus() + ";keys=" + String.join("|", side.keyFields());
  }
}
