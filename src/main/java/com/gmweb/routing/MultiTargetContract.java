package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.routing.RoutingContract.Context;
import java.util.List;
import java.util.Objects;

/**
 * Request contract of the explicit multi-target plan build (H05-MULTI-TARGET-READ-PLAN-IMPLEMENTATION R1).
 *
 * <p>It is deliberately isolated from the accepted single-target {@link RoutingContract.PreviewRequest} /
 * {@link DatasetQueryPlanner.Prepared} path: multi-target is never expressed as an implicit single target. Every target
 * must name its {@code routeId}, {@code bindingId}, {@link Context} and {@link ExpectedVersions} explicitly; the server
 * never builds physical object names from zone/region/channel/name and never searches the physical catalog.</p>
 */
public final class MultiTargetContract {
  private MultiTargetContract() {}

  public static final int MIN_TARGETS = 1;
  public static final int MAX_TARGETS = 8;
  public static final int MAX_FIELDS = 100;
  public static final int MAX_FILTERS = 30;
  public static final int MAX_SORT = 5;
  public static final int MIN_LIMIT = 1;
  public static final int MAX_LIMIT = 200;
  /** ORDERED stable key is 1..3 explicitly registered logical fields (design §3.2), never inferred. */
  public static final int MIN_STABLE_KEY = 1;
  public static final int MAX_STABLE_KEY = 3;
  /** EXPLICIT_KEY dedup keys are 1..3 explicitly registered logical fields (design §3.3), never inferred. */
  public static final int MIN_DEDUP_KEYS = 1;
  public static final int MAX_DEDUP_KEYS = 3;

  /**
   * Request-only selector. Only {@link #EXPLICIT} may be planned; {@link #ANY} and {@link #REMAINING} ("其余全部")
   * exist so that a wildcard request stays expressible and is rejected instead of being expanded into every route,
   * zone or binding.
   */
  public enum TargetSelection { EXPLICIT, ANY, REMAINING }

  /**
   * The four-version identity a caller states per target. All four entries are required: the plan freezes them and any
   * drift found while resolving is rejected as {@link MultiTargetRejection.Code#REBINDED}, never re-bound silently.
   * A newly persisted dataset, route, binding or connection starts at version zero.
   */
  public record ExpectedVersions(Long dataset, Long route, Long binding, Long connection) {
    public boolean complete() {
      return dataset != null && dataset >= 0 && route != null && route >= 0
          && binding != null && binding >= 0 && connection != null && connection >= 0;
    }
  }

  /** One explicitly selected target. A missing dimension or a wildcard selector is a request rejection. */
  public record TargetRef(TargetSelection selection, Long routeId, Long bindingId, Context context,
      ExpectedVersions expectedVersions) {
    public TargetRef {
      selection = selection == null ? TargetSelection.EXPLICIT : selection;
    }

    public TargetRef(Long routeId, Long bindingId, Context context, ExpectedVersions expectedVersions) {
      this(TargetSelection.EXPLICIT, routeId, bindingId, context, expectedVersions);
    }

    /** True when every dimension of the explicit identity is present and usable. */
    public boolean complete() {
      return selection == TargetSelection.EXPLICIT
          && routeId != null && routeId > 0 && bindingId != null && bindingId > 0
          && context != null && expectedVersions != null && expectedVersions.complete();
    }

    /** Exact duplicate detection on the request level: same route, binding, context and version statement. */
    public boolean sameExplicitTarget(TargetRef other) {
      return other != null && Objects.equals(routeId, other.routeId) && Objects.equals(bindingId, other.bindingId)
          && Objects.equals(context, other.context) && Objects.equals(expectedVersions, other.expectedVersions);
    }
  }

  /**
   * Delivery mode of one describe request (design §1.1 / §3). The read-execution slice accepts {@link #UNORDERED}
   * and, since H05-MULTI-TARGET-READ-ORDERED R1, an explicit {@link #ORDERED} request whose stable key is registered
   * and whose every target proved an exactly matching non-null unique constraint. A request without that evidence is
   * refused, never silently planned as unordered; the standalone {@code /describe} entry keeps rejecting ORDERED.
   */
  public enum ReadMode { UNORDERED, ORDERED }

  /**
   * Dedup policy of one describe request (design §3.3). {@link #NONE} keeps every row. Since
   * H05-MULTI-TARGET-READ-DEDUP R1, an {@link #EXPLICIT_KEY} request is accepted only together with
   * {@link ReadMode#ORDERED} and 1..3 distinct registered logical dedup keys; an {@link #UNORDERED} explicit-key
   * combination is still rejected, never silently read as an unordered or an undeduplicated read.
   */
  public enum DedupMode { NONE, EXPLICIT_KEY }

  /**
   * One logical query applied to every target. {@code mode} and {@code dedup} are part of the describe request
   * contract (H05-MULTI-TARGET-DESCRIBE-IMPLEMENTATION). {@code stableKey} is the ORDERED-only, caller-registered
   * stable key of 1..3 distinct logical fields (design §3.2); it is never read from the dataset form, never derived
   * from a primary key and never implied by {@code sort}. The plan-only constructor leaves mode/dedup unset so a
   * caller that only builds a plan never states a describe mode.
   */
  public record MultiTargetReadRequest(long datasetId, List<TargetRef> targets, List<String> fields,
      List<Filter> filters, List<Sort> sort, int limit, ReadMode mode, DedupMode dedup, List<String> stableKey,
      List<String> dedupKeys) {
    public MultiTargetReadRequest {
      stableKey = stableKey == null ? null : List.copyOf(stableKey);
      dedupKeys = dedupKeys == null ? null : List.copyOf(dedupKeys);
    }

    /** Accepted shape without dedup keys: ORDERED + NONE and every UNORDERED request carry none. */
    public MultiTargetReadRequest(long datasetId, List<TargetRef> targets, List<String> fields,
        List<Filter> filters, List<Sort> sort, int limit, ReadMode mode, DedupMode dedup, List<String> stableKey) {
      this(datasetId, targets, fields, filters, sort, limit, mode, dedup, stableKey, null);
    }

    /** Plan-only request: mode, dedup and stable key stay unset because planning never describes or orders. */
    public MultiTargetReadRequest(long datasetId, List<TargetRef> targets, List<String> fields,
        List<Filter> filters, List<Sort> sort, int limit) {
      this(datasetId, targets, fields, filters, sort, limit, null, null, null, null);
    }

    /**
     * Mode-bearing request without a stable key, kept for the describe/execution callers of the accepted UNORDERED
     * slice. An ORDERED request built through this constructor carries no stable key and is refused by the entry.
     */
    public MultiTargetReadRequest(long datasetId, List<TargetRef> targets, List<String> fields,
        List<Filter> filters, List<Sort> sort, int limit, ReadMode mode, DedupMode dedup) {
      this(datasetId, targets, fields, filters, sort, limit, mode, dedup, null, null);
    }

    public int targetCount() { return targets == null ? 0 : targets.size(); }

    public TargetRef targetAt(int ordinal) {
      return ordinal < 0 || targets == null || ordinal >= targets.size() ? null : targets.get(ordinal);
    }
  }

  /** Canonical, non-physical scope key of a target used for stable target identity and duplicate request detection. */
  public static String contextKey(Context context) {
    if (context == null) return "context=null";
    return "env=" + context.environmentId() + ",region=" + context.regionKey()
        + ",channel=" + context.channelKey() + ",zone=" + context.zoneId();
  }
}
