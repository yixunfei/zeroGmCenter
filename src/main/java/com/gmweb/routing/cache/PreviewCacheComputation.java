package com.gmweb.routing.cache;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadOrigin;
import com.gmweb.datasource.DataContract.ReadReceipt;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewPlan;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.service.FieldPolicyService;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * H07-PREVIEW-CACHE-AEF: single-source preview computation, the module a future cache
 * orchestrator calls when it elects a leader. Design r9 §2.2/§4 sequence, split into two
 * steps so the future coordinator can build a key, look it up and register a waiter
 * between the request frame and the source read:
 *
 * <ol>
 *   <li>{@link #begin(long, PreviewRequest, String)} — step A: one real
 *       {@link DatasetQueryPlanner#prepare(long, PreviewRequest)} (existing authorization,
 *       field gates, QuerySafety, routing and the execution stamp stay untouched), then one
 *       independent {@link PreviewCachePolicySnapshot#capture} over {@code planA.dataset()}
 *       and this request. Filter values are bound to stable ownership before the prepare
 *       (unmodifiable IN candidate snapshots, immutable scalars, IS_NULL/NOT_NULL originals
 *       never read), so the bound request is the sole semantic input of planA's physical
 *       query, the future key and the completion re-prepare. The returned plan is then
 *       frozen under the same ownership rules: every physical and fixed/enforced predicate
 *       value — including the mutable candidate lists the routing resolution parsed — is
 *       rebound into module-owned unmodifiable material before the frame exists, so no
 *       planner-owned or routing-owned mutable alias survives into D. Returns a frame only
 *       this module can construct, exposing exactly the planA/S_A material the future key
 *       builder needs. No source read happens here.</li>
 *   <li>{@link #complete(RequestFrame)} — steps D/E/F plus the freeze: one real
 *       {@link DataAccessService#read(long, com.gmweb.datasource.DataContract.ReadRequest, String)}
 *       on the frame's plan, then a fresh capture S_E over {@code planA.dataset()} and the
 *       frame's request; S_A and S_E must be {@link PreviewCachePolicySnapshot#sameAs} equal
 *       before any mapping. The real {@link DatasetResultMapper#map} consumes that same S_E.
 *       After mapping, a genuinely new {@code prepare} produces planF,
 *       {@link DatasetQueryPlanner#requireSame(ExecutionStamp, ExecutionStamp)} compares
 *       the stamps, and a fresh capture S_F must again be sameAs-equal with S_A. Only then
 *       {@link PreviewCacheValueCodec#freeze} runs — outside any lock, because this module
 *       holds none.</li>
 * </ol>
 *
 * <p>Scope: non-aggregation requests only; aggregation is refused before any prepare or
 * source read. The local response and the shareable payload stay distinguishable: the
 * outcome carries the mapped {@link ReadResult} for the caller, and the real codec
 * {@link PreviewCacheValueCodec.Classification} separately (O3 keeps the local response and
 * provides no payload). This slice registers no slot, builds no key, performs no lookup or
 * invalidation and implements no HIT/waiter branch; HTTP entry routing, feature flags and
 * identity guards belong to the future orchestration wiring. Existing
 * {@code DatasetQueryService.read/readPinned} and their callers are unchanged.
 *
 * <p>Failure closure: every real exception from prepare, source read, capture, mapping,
 * stamp/policy comparison or the freeze propagates unchanged — never wrapped into a cache
 * hit, an empty success, a timeout or a cancellation. Comparison failures use fixed
 * messages that leak no policy or data values. No retry or recomputation exists here;
 * shared FAILURE accounting and quota handling belong to the future coordinator.
 *
 * <p>Fully synchronous, stateless and thread-safe: explicit constructor injection of the
 * real planner, data access, mapper, field access and policy service; no Spring wiring,
 * background threads, configuration surface or locks.
 */
public final class PreviewCacheComputation {

  private final DatasetQueryPlanner planner;
  private final DataAccessService access;
  private final DatasetResultMapper mapper;
  private final DatasetFieldAccess fields;
  private final FieldPolicyService policies;
  private final PreviewCacheValueCodec.Limits freezeLimits;

  /** Production freeze limits (codec defaults: 200 rows / 1,000,000 bytes). */
  public PreviewCacheComputation(DatasetQueryPlanner planner, DataAccessService access,
      DatasetResultMapper mapper, DatasetFieldAccess fields, FieldPolicyService policies) {
    this(planner, access, mapper, fields, policies, null);
  }

  /**
   * Narrowing freeze limits for small-boundary verification only; {@code null} keeps the
   * codec production defaults. The limits never widen the codec's own bounds.
   */
  public PreviewCacheComputation(DatasetQueryPlanner planner, DataAccessService access,
      DatasetResultMapper mapper, DatasetFieldAccess fields, FieldPolicyService policies,
      PreviewCacheValueCodec.Limits freezeLimits) {
    this.planner = Objects.requireNonNull(planner, "planner is required");
    this.access = Objects.requireNonNull(access, "data access is required");
    this.mapper = Objects.requireNonNull(mapper, "mapper is required");
    this.fields = Objects.requireNonNull(fields, "field access is required");
    this.policies = Objects.requireNonNull(policies, "policy service is required");
    this.freezeLimits = freezeLimits;
  }

  /**
   * Step A: binds the dataset, a non-aggregation request and the actor, then performs one
   * real prepare and one independent policy capture. The request lists are defensively
   * copied and — before the first prepare — every filter value is bound to a stable
   * ownership form via {@link #frozenFilters}, so planA's physical query, the frame
   * request, the future key construction and the completion's F prepare all observe the
   * same semantically immutable query values; later caller-side mutations of the passed
   * lists or IN candidate lists never reach the completion step. Aggregation requests
   * are refused here, before any prepare, with zero source reads. The real plan returned
   * by the planner is additionally frozen into module-owned unmodifiable copies (dataset
   * fields, physical predicates, binding lists, stamp versions, notices) before it is
   * stored in the frame — and the predicate freeze goes below the containers: every
   * physical and fixed/enforced condition value is rebuilt through the same
   * {@link #frozenValue} rule, so neither a later rewrite of the source collections nor
   * a write through {@link RequestFrame#planA()} — its lists or a predicate's candidate
   * list — can change the query actually read, the mapping actually applied, the
   * completion evidence or the key built from this frame; a fixed condition whose value
   * cannot be proven frozen fails closed here, before any source read or publication.
   */
  public RequestFrame begin(long datasetId, PreviewRequest request, String actor) {
    Objects.requireNonNull(request, "request is required");
    Objects.requireNonNull(actor, "actor is required");
    Objects.requireNonNull(request.context(), "request context is required");
    Objects.requireNonNull(request.fields(), "request fields are required");
    Objects.requireNonNull(request.filters(), "request filters are required");
    Objects.requireNonNull(request.sort(), "request sort is required");
    if (request.aggregation() != null) {
      throw new IllegalArgumentException("预览缓存单次计算仅支持非聚合请求");
    }
    PreviewRequest bound = new PreviewRequest(request.context(),
        List.copyOf(request.fields()), frozenFilters(request.filters()),
        List.copyOf(request.sort()), request.limit(), null,
        request.filterGroup() == null ? null : request.filterGroup().mapFilters(PreviewCacheComputation::frozenFilter));
    // A real prepare is not immutable material: the dataset fields come straight from the
    // catalog view, the predicates from a fresh ArrayList, the binding/notices lists and the
    // stamp's version map from downstream resolution. This frame owns what D, the mapper, the
    // F comparison and the future key build actually consume, so freeze it here, once, before
    // any of them can observe it.
    DatasetQueryPlanner.Prepared planA = frozenPlan(planner.prepare(datasetId, bound));
    PreviewCachePolicySnapshot snapshotA = samplePolicies(
        planA.dataset(), bound, isElasticsearch(planA));
    return new RequestFrame(datasetId, bound, actor, planA, snapshotA);
  }

  private static boolean isElasticsearch(DatasetQueryPlanner.Prepared plan) {
    return "ELASTICSEARCH".equals(plan.summary().sourceType());
  }

  private PreviewCachePolicySnapshot samplePolicies(DatasetView dataset, PreviewRequest request, boolean direct) {
    return direct ? PreviewCachePolicySnapshot.captureDirect(dataset, request, fields, policies)
        : PreviewCachePolicySnapshot.capture(dataset, request, fields, policies);
  }

  /**
   * Freezes one real plan into module-owned unmodifiable copies. The planner's
   * {@link DatasetQueryPlanner.Prepared} is a record but not immutable: the dataset field
   * list is the catalog's own list (see {@code DatasetCatalogService.view} →
   * {@code RoutingJson.fields}), the physical predicate list is a fresh ArrayList holding
   * the routing resolution's own {@code Filter} elements, and the binding/notices lists and
   * the stamp's version map are downstream resolution material. Every nested collection
   * consumed by the source read, the mapper, the F comparison or the key build is copied
   * once here. The element records ({@code Field}, {@code FieldMapping}, {@code ScopeColumn},
   * {@code Sort}) are immutable, but a {@code Filter} record only pins its field/operator
   * components — its {@code Object} value may be the mutable candidate list the routing
   * resolution parsed (fixed/enforced conditions reach the physical query as those exact
   * elements, see {@code DatasetCatalogService.view} → {@code DatasetRoutingService.resolve}
   * → {@code DatasetQueryPlanner.prepare}). Every predicate is therefore rebuilt around a
   * value this module froze itself ({@link #frozenFilterList} → {@link #frozenValue}), and
   * no planner-owned or routing-owned element survives into the frame: the mutable aliases
   * between the physical predicates, the binding's fixed filters and the resolution source
   * collections are all cut. A value that cannot be proven frozen fails closed here, before
   * any source read or publication. Scope is deliberately the business material this slice
   * depends on — no repository-wide DTO refactor, no widening of the key's ordered name/type
   * schema contract, and external mutable scalar handling stays untouched.
   */
  private static DatasetQueryPlanner.Prepared frozenPlan(DatasetQueryPlanner.Prepared plan) {
    Map<Filter, Filter> frozenElements = new IdentityHashMap<>();
    return new DatasetQueryPlanner.Prepared(frozenDataset(plan.dataset()),
        frozenPhysical(plan.physical(), frozenElements), frozenBinding(plan.binding(), frozenElements),
        frozenSummary(plan.summary()));
  }

  /** Module-owned dataset view: the ordered field list is copied, its immutable fields stay. */
  private static DatasetView frozenDataset(DatasetView dataset) {
    return new DatasetView(dataset.id(), dataset.gameId(), dataset.key(), dataset.name(),
        readonly(dataset.fields()), dataset.version());
  }

  /**
   * Module-owned physical query: every predicate is rebuilt around a frozen value
   * ({@link #frozenFilterList}), and the fields/sort lists are re-wrapped. This is the
   * request the source read actually consumes in {@link #complete}.
   */
  private static ReadRequest frozenPhysical(ReadRequest physical, Map<Filter, Filter> frozenElements) {
    return new ReadRequest(physical.namespace(), physical.object(), readonly(physical.fields()),
        frozenFilterList(physical.filters(), frozenElements), readonly(physical.sort()), physical.limit(),
        physical.aggregation(), physical.httpPagination(), physical.httpOffsetPagination(),
        physical.httpCursorPagination(),
        physical.filterGroup() == null ? null : physical.filterGroup().mapFilters(PreviewCacheComputation::frozenFilter));
  }

  /**
   * Module-owned binding: the mapping and scope-column lists are re-wrapped, and the
   * fixed-filter list is rebuilt element by element through the same ownership rule as
   * the physical predicates, so the two views share only frozen material.
   */
  private static BindingView frozenBinding(BindingView binding, Map<Filter, Filter> frozenElements) {
    return new BindingView(binding.id(), binding.datasetId(), binding.dataSourceId(), binding.name(),
        binding.namespace(), binding.object(), readonly(binding.mapping()),
        frozenFilterList(binding.fixedFilters(), frozenElements), readonly(binding.scopeColumns()),
        binding.distribution(), binding.enabled(), binding.version(), binding.httpPagination(),
        binding.httpOffsetPagination(), binding.httpCursorPagination());
  }

  /**
   * Module-owned copy of one plan filter list, the plan-side twin of {@link #frozenFilters}.
   * Every predicate is rebuilt around a value this module froze itself via
   * {@link #frozenValue}, so the executed physical query and the binding's fixed-filter
   * view can no longer be rewritten through the planner-owned {@code Filter} elements or
   * through the candidate lists the routing resolution parsed: a write attempted through
   * {@code physical().filters().get(i).value()} or {@code binding().fixedFilters().get(i)
   * .value()} fails on the unmodifiable snapshot instead of desynchronizing D from the
   * published key. One identity map is shared per plan so an element the planner copied
   * into both lists freezes once and both lists carry the same frozen record — the
   * element-level aliasing between the two views is kept, but only on frozen material.
   * Null elements are kept for the real downstream validators to judge exactly as before.
   * A predicate value that cannot be proven frozen (an unprovable Number, including a
   * BigDecimal/BigInteger subclass) fails closed here with the fixed early-rejection
   * message — before any source read or publication, echoing no value detail. Shapes the
   * real source validation rejects (non-list IN values, null or non-scalar candidates)
   * travel untouched and close at D, never producing a frame escape or a shared result.
   */
  private static List<Filter> frozenFilterList(List<Filter> filters, Map<Filter, Filter> frozenElements) {
    List<Filter> bound = new ArrayList<>(filters.size());
    for (Filter filter : filters) {
      if (filter == null) {
        bound.add(null);
        continue;
      }
      Filter frozen = frozenElements.get(filter);
      if (frozen == null) {
        frozen = frozenFilter(filter);
        frozenElements.put(filter, frozen);
      }
      bound.add(frozen);
    }
    return Collections.unmodifiableList(bound);
  }

  /** Module-owned summary: the stamp, its version map and the notices are captured here once. */
  private static PreviewPlan frozenSummary(PreviewPlan summary) {
    return new PreviewPlan(summary.datasetId(), summary.datasetName(), summary.sourceType(), summary.routeName(),
        summary.context(), summary.limit(), summary.maxBytes(), summary.timeoutSeconds(),
        summary.enforcedConditionCount(), summary.paginationMode(), frozenStamp(summary.stamp()),
        readonly(summary.notices()), summary.timeBucketSupport());
  }

  /** One unmodifiable copy of an execution stamp; the version map is its only mutable member. */
  private static ExecutionStamp frozenStamp(ExecutionStamp stamp) {
    return new ExecutionStamp(stamp.datasetId(), stamp.routeId(), stamp.bindingId(), stamp.connectionId(),
        Collections.unmodifiableMap(new LinkedHashMap<>(stamp.versions())));
  }

  /** Unmodifiable copy that keeps null elements for the real downstream validators to judge. */
  private static <T> List<T> readonly(List<T> source) {
    return Collections.unmodifiableList(new ArrayList<>(source));
  }

  /** Fixed early-rejection message; deliberately carries no rejected value detail. */
  private static final String UNSUPPORTED_MUTABLE_SCALAR =
      "预览筛选值必须为不可变标量，请使用字符串、布尔或标准数值类型";

  /**
   * Ownership binding of the filter list, run in {@link #begin} before the first prepare.
   * Every filter is rebuilt around a value this module froze itself, so one immutable
   * semantic value flows into planA's physical query (the planner copies the reference),
   * the frame request, the future key construction and the completion's F prepare:
   * rewriting the caller's original candidate list after begin can never desynchronize
   * the key from the source read. The existing QuerySafety/PreviewCacheKey semantics are
   * preserved and no mirror validation happens here — shapes the real prepare rejects
   * travel untouched and never escape into a frame, because prepare throws first:
   *
   * <ul>
   *   <li>{@code IS_NULL}/{@code NOT_NULL}: the original value never participates in the
   *       query or the key, so it is never read or stringified here; the bound value is
   *       {@code null}.</li>
   *   <li>{@code IN}: a List value is re-bound as an unmodifiable snapshot in candidate
   *       order (duplicates and null candidates kept for the real prepare to judge); a
   *       non-List value stays as it is and is rejected by the real prepare.</li>
   *   <li>Other operators: {@code null}, String, Boolean and the immutable JDK Numbers
   *       are kept as-is (immutable by class; the extensible BigDecimal/BigInteger count
   *       only as their exact JDK classes — a subclass can override {@code toString()},
   *       cannot be proven immutable and is rejected like any other unfreezable Number);
   *       a Number outside that set is acceptable to QuerySafety but cannot be safely
   *       frozen and is explicitly rejected before the prepare; every other shape stays
   *       as it is and is rejected by the real prepare.</li>
   *   <li>A null operator or a null filter element is left to the real prepare / the list
   *       copy to reject exactly as before — no frame can escape with them.</li>
   * </ul>
   */
  private static List<Filter> frozenFilters(List<Filter> filters) {
    List<Filter> bound = new ArrayList<>(filters.size());
    for (Filter filter : filters) {
      bound.add(filter == null ? null
          : frozenFilter(filter));
    }
    return List.copyOf(bound); // null elements fail here, exactly as the previous copy did
  }

  private static Filter frozenFilter(Filter filter) {
    return filter.withValue(frozenValue(filter));
  }

  /**
   * Freezes one filter value by its operator; never reads an IS_NULL/NOT_NULL original.
   * One cohesive rule serving both ownership boundaries: the request filters bound in
   * {@link #begin} before the first prepare ({@link #frozenFilters}) and the planner-output
   * predicates frozen after the prepare ({@link #frozenFilterList}) — fixed/enforced
   * conditions are bound by the exact same candidate/scalar discipline, so the physical
   * query cannot be rewritten through either the caller's or the routing resolution's
   * mutable material.
   */
  private static Object frozenValue(Filter filter) {
    Operator operator = filter.operator();
    if (operator == null) return filter.value(); // the real prepare rejects; no frame escapes
    if (operator == Operator.IS_NULL || operator == Operator.NOT_NULL) return null;
    if (operator == Operator.IN) return frozenCandidates(filter.value());
    return frozenScalar(filter.value());
  }

  /** Unmodifiable snapshot of the IN candidates in request order; mutable scalars rejected. */
  private static Object frozenCandidates(Object value) {
    if (!(value instanceof List<?> candidates)) return value; // the real prepare rejects
    List<Object> bound = new ArrayList<>(candidates.size());
    for (Object candidate : candidates) {
      if (candidate instanceof Number number && !isImmutableNumber(number)) {
        throw new IllegalArgumentException(UNSUPPORTED_MUTABLE_SCALAR);
      }
      bound.add(candidate); // null or non-scalar candidates stay for the real prepare to reject
    }
    return Collections.unmodifiableList(bound);
  }

  /** Keeps null/String/Boolean/immutable Numbers; rejects unfreezable Numbers up front. */
  private static Object frozenScalar(Object value) {
    if (value instanceof Number number && !isImmutableNumber(number)) {
      throw new IllegalArgumentException(UNSUPPORTED_MUTABLE_SCALAR);
    }
    return value; // other shapes are rejected by the real prepare; no frame escapes
  }

  /**
   * The Number types whose instances are immutable, so a bound reference cannot drift. The JDK
   * wrapper types are final, so {@code instanceof} already proves the exact class; the extensible
   * {@link BigDecimal}/{@link BigInteger} are matched by exact class instead, because a subclass
   * can override {@code toString()} and drift after the key is built while the real QuerySafety
   * normalization ({@code String.valueOf} at the A/K/D time points) keeps succeeding on every
   * read. Such subclasses join every other unprovable Number in the early fixed-message
   * rejection before the first prepare.
   */
  static boolean isImmutableNumber(Number number) {
    return number instanceof Integer || number instanceof Long || number instanceof Short
        || number instanceof Byte || number.getClass() == BigInteger.class
        || number.getClass() == BigDecimal.class
        || number instanceof Float || number instanceof Double;
  }

  /**
   * Steps D/E/F and the freeze for one frame issued by {@link #begin}. The caller's own
   * verdict is never trusted: no precomputed "verified" state exists on the frame, every
   * comparison runs again here. Exactly one source read happens per call; calling this
   * method more than once on the same frame is the caller's (future coordinator's)
   * responsibility. Any failure propagates the original exception and produces no local
   * result, no shareable payload and no freeze.
   */
  public Outcome complete(RequestFrame frame) {
    CompletedRead read = validateAndMap(frame);
    PreviewCacheValueCodec.Classification classification = freezeLimits == null
        ? PreviewCacheValueCodec.freeze(read.response())
        : PreviewCacheValueCodec.freeze(read.response(), freezeLimits);
    return new Outcome(read.response(), classification, frozenStamp(read.stamp()), read.policySnapshot(), frame, read.fetchedAt());
  }

  /** Delivers a checked source result without building a cache payload. */
  ReadResult completeDirect(RequestFrame frame) {
    CompletedRead read = validateAndMap(frame);
    return read.response().withReceipt(new ReadReceipt(read.fetchedAt(), ReadOrigin.SOURCE, false, false));
  }

  private CompletedRead validateAndMap(RequestFrame frame) {
    Objects.requireNonNull(frame, "frame is required");
    if (frame.getClass() != RequestFrame.class) {
      throw new IllegalArgumentException("未知的请求帧类型");
    }
    // D: exactly one source read on the frame's own plan and actor; the data access layer
    // keeps its existing auditing, this module adds, reorders or fakes none of it.
    ReadResult source = access.read(frame.planA.binding().dataSourceId(),
        frame.planA.physical(), frame.actor());
    Instant fetchedAt = Instant.now();
    // E: fresh capture before any mapping, same routine as A (planA.dataset, this request).
    PreviewCachePolicySnapshot snapshotE = samplePolicies(frame.planA.dataset(), frame.request, frame.directSource());
    if (!frame.snapshotA.sameAs(snapshotE)) {
      throw new IllegalStateException("预览期间字段策略发生变化，已放弃本次结果");
    }
    // Mapping actually consumes the S_E that just passed the comparison.
    ReadResult mapped = mapper.map(frame.planA, frame.request, source, snapshotE);
    // F: a genuinely new prepare and a fresh capture — never a reuse of A or E.
    DatasetQueryPlanner.Prepared planF = planner.prepare(frame.datasetId, frame.request);
    frame.planA.requireSameRouteAndScope(planF);
    PreviewCachePolicySnapshot snapshotF = samplePolicies(planF.dataset(), frame.request, frame.directSource());
    if (!frame.snapshotA.sameAs(snapshotF)) {
      throw new IllegalStateException("查询完成后字段策略发生变化，已放弃本次结果");
    }
    return new CompletedRead(mapped, planF.summary().stamp(), snapshotF, fetchedAt);
  }

  private record CompletedRead(ReadResult response, ExecutionStamp stamp, PreviewCachePolicySnapshot policySnapshot,
      Instant fetchedAt) {}

  /**
   * Immutable request frame binding one dataset, one non-aggregation request and one actor.
   * Constructed only by {@link PreviewCacheComputation#begin}; the bound lists are
   * unmodifiable copies and the bound filter values are frozen (unmodifiable IN candidate
   * snapshots, immutable scalars, {@code null} for IS_NULL/NOT_NULL), so the request getter
   * never re-exposes a mutable caller value. The exposed planA is a module-owned frozen copy
   * of the real plan: its nested collections are unmodifiable and every predicate — request
   * or fixed/enforced — was rebuilt around a module-frozen value, so a write through
   * {@code planA().physical().filters()}, {@code planA().binding().fixedFilters()},
   * {@code planA().dataset().fields()}, {@code planA().binding().mapping()},
   * {@code planA().summary().stamp().versions()} or through a predicate's IN candidate list
   * ({@code physical().filters().get(i).value()}) fails or stays inert. The source read,
   * mapping, evidence and key of this frame can never be rebound by a later rewrite of the
   * collections, elements or candidate lists the planner, routing or catalog own.
   * Carries no verdict of its own: completion always re-runs every comparison. Exposes the
   * planA and S_A the future key builder needs.
   */
  public static final class RequestFrame {
    private final long datasetId;
    private final PreviewRequest request;
    private final String actor;
    private final DatasetQueryPlanner.Prepared planA;
    private final PreviewCachePolicySnapshot snapshotA;

    private RequestFrame(long datasetId, PreviewRequest request, String actor,
        DatasetQueryPlanner.Prepared planA, PreviewCachePolicySnapshot snapshotA) {
      this.datasetId = datasetId;
      this.request = request;
      this.actor = actor;
      this.planA = planA;
      this.snapshotA = snapshotA;
    }

    public long datasetId() { return datasetId; }

    /** The bound request copy; its lists are unmodifiable, later caller mutations never apply. */
    public PreviewRequest request() { return request; }

    public String actor() { return actor; }

    /**
     * The frozen plan from step A; future key material, not an authorization shortcut. This is
     * the module-owned instance the completion itself consumes, with unmodifiable nested
     * collections, so callers can read it but cannot write the executed query, the mapped
     * schema or the key/evidence material back through this getter.
     */
    public DatasetQueryPlanner.Prepared planA() { return planA; }
    boolean directSource() { return isElasticsearch(planA); }

    /** The S_A captured in step A; future key material, not an authorization shortcut. */
    public PreviewCachePolicySnapshot snapshotA() { return snapshotA; }

    @Override public String toString() { return "RequestFrame[redacted]"; }
  }

  /**
   * One completed computation. Carries the local mapped response for the caller and, kept
   * strictly separate, the real codec classification for the future coordinator: O1/O2
   * provide the frozen shareable payload, O3 provides none while the local response stays
   * legal. Also carries the execution stamp that passed the F comparison and the final
   * policy snapshot S_F, content-equal (sameAs) with the A and E captures by protocol.
   * Constructed only by this module. The originating {@link RequestFrame} is retained
   * privately so the future publication carrier can derive itself from a proven
   * frame/outcome pair; it is invisible to external callers and never re-exposed.
   */
  public static final class Outcome {
    private final ReadResult response;
    private final PreviewCacheValueCodec.Classification classification;
    private final ExecutionStamp stamp;
    private final PreviewCachePolicySnapshot policySnapshot;
    private final RequestFrame origin;
    private final java.time.Instant fetchedAt;

    private Outcome(ReadResult response, PreviewCacheValueCodec.Classification classification,
        ExecutionStamp stamp, PreviewCachePolicySnapshot policySnapshot, RequestFrame origin, java.time.Instant fetchedAt) {
      this.response = response;
      this.classification = classification;
      this.stamp = stamp;
      this.policySnapshot = policySnapshot;
      this.origin = origin;
      this.fetchedAt = fetchedAt;
    }

    /** The frame this outcome was computed from; package-private binding material only. */
    RequestFrame origin() { return origin; }
    java.time.Instant fetchedAt() { return fetchedAt; }

    /** Local response for the requesting caller; independent of the shareable payload. */
    public ReadResult response() { return response; }

    /** Real codec classification; O3 leaves {@code payload()} absent. */
    public PreviewCacheValueCodec.Classification classification() { return classification; }

    /** The execution stamp that passed the F comparison (same as the A stamp). */
    public ExecutionStamp stamp() { return stamp; }

    /** The S_F that passed; content-equal with S_A and S_E, evidence for future storage. */
    public PreviewCachePolicySnapshot policySnapshot() { return policySnapshot; }

    @Override public String toString() { return "Outcome[redacted]"; }
  }
}
