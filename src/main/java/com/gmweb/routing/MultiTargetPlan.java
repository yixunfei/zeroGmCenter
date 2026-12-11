package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

/**
 * Immutable result of a multi-target plan build. A plan is a planning record, not a readable cursor: it holds no lease,
 * no session, no open cursor and no row state. Physical namespace/object and enforced filters are copied from the
 * binding registration / resolution only; they are never derived from zone, region, channel or dataset name.
 */
public final class MultiTargetPlan {
  private MultiTargetPlan() {}

  /** Every plan produced by this slice is logically planned and not yet described or read. */
  public static final String STATE_PLANNED = "PLANNED";
  /** This slice implements no partial success: one rejected required target rejects the whole plan. */
  public static final String COMPLETENESS_ALL_REQUIRED_FAIL_CLOSED = "ALL_REQUIRED_FAIL_CLOSED";

  /** Verified, frozen four versions. Built from {@link ExpectedVersions} only after equality with the resolution. */
  public record FrozenVersions(long dataset, long route, long binding, long connection) {
    public static FrozenVersions of(ExpectedVersions versions) {
      return new FrozenVersions(versions.dataset(), versions.route(), versions.binding(), versions.connection());
    }
  }

  /**
   * Logical request snapshot: logical field/filter/sort names and limit, no physical names, no SQL, no credentials.
   * Filter values are deeply frozen through {@link MultiTargetFilterValues}, so neither the caller's original request
   * lists nor any shape exposed by this record can change the snapshot afterwards; shapes that cannot be frozen
   * reliably are rejected here as a last-resort guard after the planner's stable rejection.
   *
   * <p>{@code stableKey} is the ORDERED-only, explicitly registered logical stable key of the request (design §3.2).
   * It is empty for {@code UNORDERED} and is never inferred from the dataset form, a primary key or the sort list.
   * {@code dedupKeys} is the EXPLICIT_KEY-only, explicitly registered logical dedup key list of the request
   * (design §3.3); it is empty for {@code NONE} and for every UNORDERED shape.</p>
   */
  public record QuerySnapshot(List<String> fields, List<Filter> filters, List<Sort> sort, int limit,
      List<String> stableKey, List<String> dedupKeys) {
    public QuerySnapshot {
      fields = List.copyOf(fields);
      filters = MultiTargetFilterValues.frozen(filters);
      sort = List.copyOf(sort);
      stableKey = stableKey == null ? List.of() : List.copyOf(stableKey);
      dedupKeys = dedupKeys == null ? List.of() : List.copyOf(dedupKeys);
    }

    /** Accepted UNORDERED shape: no stable key is registered. */
    public QuerySnapshot(List<String> fields, List<Filter> filters, List<Sort> sort, int limit) {
      this(fields, filters, sort, limit, List.of());
    }

    /** Accepted ORDERED + NONE shape: a stable key is registered and no dedup key exists. */
    public QuerySnapshot(List<String> fields, List<Filter> filters, List<Sort> sort, int limit,
        List<String> stableKey) {
      this(fields, filters, sort, limit, stableKey, List.of());
    }
  }

  /** Facts to re-verify later (describe/open before commit); no cursor or type evidence exists in the planning slice. */
  public record Dependency(long routeId, long bindingId, long connectionId, FrozenVersions versions,
      String policyStamp, boolean connectionEnabled) {}

  /**
   * One planned target, kept in input order by {@code ordinal}. Enforced filter values are deeply frozen copies.
   * {@code binding} is the registration the planner already resolved; describe reads its mapping and never re-resolves
   * the route. It is not part of the caller-visible summary.
   */
  public record TargetPlan(int ordinal, String targetId, long routeId, long bindingId, Context context,
      String namespace, String object, List<Filter> enforcedFilters, FrozenVersions versions, String policyStamp,
      String connectionType, Dependency dependency, BindingView binding) {
    public TargetPlan {
      enforcedFilters = MultiTargetFilterValues.frozen(enforcedFilters);
    }
  }

  /**
   * Whole plan. {@code auditDigest} is a stable digest over the restricted summary, never over physical detail.
   *
   * <p>{@code mode} and {@code dedup} are the delivery contract the plan was accepted under (design §1.1/§3):
   * {@code ORDERED} only with a registered stable key and a {@code NONE} dedup. The mode stays {@code null} for a
   * plan-only build that never stated a describe mode; such a plan is never handed to a row read.</p>
   */
  public record Plan(String planId, long datasetId, String datasetKey, String datasetName, String state,
      String completenessRule, QuerySnapshot query, List<TargetPlan> targets, String auditDigest, Instant createdAt,
      MultiTargetContract.ReadMode mode, MultiTargetContract.DedupMode dedup) {
    public Plan {
      targets = List.copyOf(targets);
    }

    /**
     * The accepted plan shape of the plan-only and UNORDERED slices: no explicit mode is recorded and the dedup is
     * the accepted {@code NONE}. A caller that does not state a mode never gets an ORDERED plan.
     */
    public Plan(String planId, long datasetId, String datasetKey, String datasetName, String state,
        String completenessRule, QuerySnapshot query, List<TargetPlan> targets, String auditDigest, Instant createdAt) {
      this(planId, datasetId, datasetKey, datasetName, state, completenessRule, query, targets, auditDigest,
          createdAt, null, null);
    }

    public int targetCount() { return targets.size(); }
  }

  /** One target as summarised for a caller: explicit identity and versions, without physical objects or policy detail. */
  public record TargetSummary(int ordinal, String targetId, long routeId, long bindingId, long connectionId,
      FrozenVersions versions) {}

  /** Caller-visible projection of a plan: no namespace/object, enforced filters, policy stamp or SQL. */
  public record Summary(String planId, long datasetId, String datasetKey, String state, int targetCount,
      List<TargetSummary> targets, String auditDigest) {
    public Summary {
      targets = List.copyOf(targets);
    }
  }

  /**
   * Stable SHA-256 digest. {@code canonicalText} must already be restricted to plan id, target count, ordinals,
   * route/binding/connection ids, four versions and policy stamp - never physical names, filter values or SQL.
   */
  public static String digestOf(String canonicalText) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(canonicalText.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /** Caller-visible summary projection; the source of truth for the plan remains {@link Plan}. */
  public static Summary summaryOf(Plan plan) {
    return new Summary(plan.planId(), plan.datasetId(), plan.datasetKey(), plan.state(), plan.targetCount(),
        plan.targets().stream().map(target -> new TargetSummary(target.ordinal(), target.targetId(), target.routeId(),
            target.bindingId(), target.dependency().connectionId(), target.versions())).toList(),
        plan.auditDigest());
  }

  /** Canonical restricted text hashed into {@link Plan#auditDigest()}. */
  public static String canonicalDigestText(Plan plan) {
    StringBuilder text = new StringBuilder().append("planId=").append(plan.planId())
        .append(";datasetId=").append(plan.datasetId()).append(";targetCount=").append(plan.targetCount());
    for (TargetPlan target : plan.targets()) {
      text.append(";t").append(target.ordinal()).append('=').append(target.routeId()).append('/')
          .append(target.bindingId()).append('/').append(target.dependency().connectionId()).append('/')
          .append(target.versions().dataset()).append('.').append(target.versions().route()).append('.')
          .append(target.versions().binding()).append('.').append(target.versions().connection())
          .append('/').append(target.policyStamp());
    }
    return text.toString();
  }
}
