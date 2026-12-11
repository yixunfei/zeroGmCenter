package com.gmweb.routing;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataConnector;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetPlan.Dependency;
import com.gmweb.routing.MultiTargetPlan.FrozenVersions;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.QuerySnapshot;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.security.AuthorizationService;
import java.time.Instant;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * Builds an explicit multi-target plan before the first read (H05-MULTI-TARGET-READ-PLAN-IMPLEMENTATION R1; value
 * freezing and unambiguous source identity per R2).
 *
 * <p>Stage order: request shape (E1) -> entry {@code query:read} -> dataset and shared field policy -> per-target
 * authorization (E2) -> per-target resolution, binding identity, connector capability and four-version equality (E3)
 * -> normalised duplicate-source check. Any failure rejects the whole plan; there is no partial success. Every
 * authorization or resolution fact comes from the existing {@link DatasetAuthorization}, {@link DatasetRoutingService}
 * and {@link DatasetCatalogService}; the planner never derives physical objects from zone/region/channel/name.</p>
 *
 * <p>Planning opens no connection, calls no {@code fields}, takes no lease, opens no cursor and dispatches no
 * {@code executeQuery}: the only connector interaction is {@link DataConnector#capability()} from the catalog.</p>
 */
@Service
public class MultiTargetPlanner {
  private final AuthorizationService authorization;
  private final DatasetAuthorization datasetAuthorization;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetFieldAccess fields;
  private final DataConnectionService connections;
  private final ConnectorCatalog connectors;
  private final DatasetResultMapper results;
  private final MultiTargetAudit audit;

  public MultiTargetPlanner(AuthorizationService authorization, DatasetAuthorization datasetAuthorization,
      DatasetCatalogService catalog, DatasetRoutingService routing, DatasetFieldAccess fields,
      DataConnectionService connections, ConnectorCatalog connectors, DatasetResultMapper results,
      MultiTargetAudit audit) {
    this.authorization = authorization;
    this.datasetAuthorization = datasetAuthorization;
    this.catalog = catalog;
    this.routing = routing;
    this.fields = fields;
    this.connections = connections;
    this.connectors = connectors;
    this.results = results;
    this.audit = audit;
  }

  /** Builds an immutable plan or rejects the whole request with one stable code and one restricted audit record. */
  public Plan plan(MultiTargetReadRequest request) {
    String planId = MultiTargetAudit.newPlanId();
    try {
      Shape shape = validate(request, planId);
      entry(shape, planId);
      DatasetView dataset = dataset(shape, planId);
      fields(shape, dataset, planId);
      authorize(shape, planId);
      return build(planId, shape, dataset);
    } catch (MultiTargetRejection rejection) {
      audit.rejected(rejection, auditTarget(request));
      throw rejection;
    }
  }

  private static long auditTarget(MultiTargetReadRequest request) {
    return request == null || request.datasetId() <= 0 ? MultiTargetRejection.NO_TARGET_ORDINAL : request.datasetId();
  }

  private static MultiTargetRejection reject(Code code, String planId, int targetCount, int ordinal) {
    return MultiTargetRejection.of(code, planId, targetCount, ordinal);
  }

  /** E1: every dimension is explicit, target count is 1..8 and the request carries no wildcard selection. */
  private Shape validate(MultiTargetReadRequest request, String planId) {
    int targetCount = request == null ? 0 : request.targetCount();
    if (request == null || request.datasetId() <= 0) throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    if (targetCount < MultiTargetContract.MIN_TARGETS || targetCount > MultiTargetContract.MAX_TARGETS)
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    List<String> projection = projection(request, planId);
    List<Filter> filters = filters(request, planId);
    List<Sort> sort = sort(request, planId);
    List<String> stableKey = modeShape(request, planId);
    List<String> dedupKeys = dedupKeys(request, planId);
    if (request.limit() < MultiTargetContract.MIN_LIMIT || request.limit() > MultiTargetContract.MAX_LIMIT)
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    List<TargetRef> seen = new ArrayList<>();
    for (int ordinal = 0; ordinal < targetCount; ordinal++) {
      TargetRef target = request.targetAt(ordinal);
      if (target == null || !target.complete()) throw reject(Code.REQUEST_INVALID, planId, targetCount, ordinal);
      for (TargetRef earlier : seen) if (earlier.sameExplicitTarget(target))
        throw reject(Code.REQUEST_INVALID, planId, targetCount, ordinal);
      seen.add(target);
    }
    return new Shape(request, projection, filters, sort, stableKey, dedupKeys);
  }

  /**
   * E1 request shape of the mode/dedup/stable-key combination (design §1.1/§3.2/§3.3).
   * {@code DedupMode.EXPLICIT_KEY} is admitted for {@code ORDERED} only (H05-MULTI-TARGET-READ-DEDUP D01); every
   * other mode is refused as a request shape violation before any lease or row query. {@code ORDERED} needs
   * an explicitly registered stable key of 1..3 distinct logical fields (mutual distinctness is checked here, never
   * inferred from the dataset form or a physical primary key). {@code UNORDERED} carries no stable key. A null mode
   * is the plan-only request of the accepted plan slice and is not refused here; the describe entry owns that check.
   */
  private static List<String> modeShape(MultiTargetReadRequest request, String planId) {
    int targetCount = request.targetCount();
    if (request.dedup() == MultiTargetContract.DedupMode.EXPLICIT_KEY
        && request.mode() != null && request.mode() != MultiTargetContract.ReadMode.ORDERED)
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    if (request.mode() != MultiTargetContract.ReadMode.ORDERED) return List.of();
    List<String> stableKey = request.stableKey();
    if (stableKey == null || stableKey.size() < MultiTargetContract.MIN_STABLE_KEY
        || stableKey.size() > MultiTargetContract.MAX_STABLE_KEY)
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    for (String field : stableKey) if (field == null || field.isBlank())
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    if (new HashSet<>(stableKey).size() != stableKey.size())
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    return List.copyOf(stableKey);
  }

  /**
   * E1 request shape of the EXPLICIT_KEY dedup keys (design §3.3): exactly 1..3 distinct, non-blank logical fields,
   * explicitly registered and never inferred. The list is legal only together with
   * {@code DedupMode.EXPLICIT_KEY}; registering keys under {@code NONE} is refused instead of being silently
   * ignored, and EXPLICIT_KEY without a valid key list fails the same way. Any violation rejects the whole plan
   * before any dataset, lease or row is touched.
   */
  private static List<String> dedupKeys(MultiTargetReadRequest request, String planId) {
    int targetCount = request.targetCount();
    List<String> keys = request.dedupKeys();
    if (request.dedup() != MultiTargetContract.DedupMode.EXPLICIT_KEY) {
      if (keys != null && !keys.isEmpty())
        throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
      return List.of();
    }
    if (keys == null || keys.size() < MultiTargetContract.MIN_DEDUP_KEYS
        || keys.size() > MultiTargetContract.MAX_DEDUP_KEYS)
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    for (String field : keys) if (field == null || field.isBlank())
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    if (new HashSet<>(keys).size() != keys.size())
      throw reject(Code.REQUEST_INVALID, planId, targetCount, MultiTargetRejection.NO_TARGET_ORDINAL);
    return List.copyOf(keys);
  }

  private static List<String> projection(MultiTargetReadRequest request, String planId) {
    if (request.fields() == null || request.fields().isEmpty() || request.fields().size() > MultiTargetContract.MAX_FIELDS)
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    for (String field : request.fields()) if (field == null || field.isBlank())
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    if (new HashSet<>(request.fields()).size() != request.fields().size())
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    return List.copyOf(request.fields());
  }

  private static List<Filter> filters(MultiTargetReadRequest request, String planId) {
    if (request.filters() == null || request.filters().size() > MultiTargetContract.MAX_FILTERS)
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    for (Filter filter : request.filters()) if (filter == null || filter.operator() == null || filter.field() == null
        || filter.field().isBlank() || filter.usesRelativeTime() || filter.relativeTime() != null)
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    try {
      return MultiTargetFilterValues.frozen(request.filters());
    } catch (IllegalArgumentException e) {
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    }
  }

  private static List<Sort> sort(MultiTargetReadRequest request, String planId) {
    if (request.sort() == null || request.sort().size() > MultiTargetContract.MAX_SORT)
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    for (Sort item : request.sort()) if (item == null || item.field() == null || item.field().isBlank())
      throw reject(Code.REQUEST_INVALID, planId, request.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    return List.copyOf(request.sort());
  }

  private DatasetView dataset(Shape shape, String planId) {
    try {
      Dataset dataset = catalog.require(shape.request().datasetId());
      return catalog.view(dataset);
    } catch (IllegalArgumentException e) {
      throw reject(Code.NOT_FOUND, planId, shape.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    }
  }

  /** Shared field policy gate: the logical fields, filters and sort must be allowed for this dataset. */
  private void fields(Shape shape, DatasetView dataset, String planId) {
    try {
      List<String> searched = new ArrayList<>(shape.stableKey());
      // EXPLICIT_KEY dedup keys are read and compared like sort/stable-key fields, so each carries a SEARCH
      // decision through the same single DatasetFieldAccess implementation (design §3.3, M38 shape).
      searched.addAll(shape.dedupKeys());
      if (searched.isEmpty()) fields.require(dataset.id(), shape.fields(), shape.filters(), shape.sort());
      else fields.require(dataset.id(), shape.fields(), shape.filters(), shape.sort(), searched);
    } catch (AccessDeniedException e) {
      throw reject(Code.FORBIDDEN, planId, shape.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    }
  }

  /** The plan build entry requires {@code query:read} before any dataset is read or any target is looked at. */
  private void entry(Shape shape, String planId) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) throw reject(Code.FORBIDDEN, planId, shape.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    try {
      authorization.require(authentication, "query:read");
    } catch (AccessDeniedException e) {
      throw reject(Code.FORBIDDEN, planId, shape.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    }
  }

  /**
   * E2: every target is authorized before any target is resolved, so a single unauthorized target rejects the whole
   * plan with zero resolution work. {@link DatasetAuthorization#require} keeps its accepted behaviour: ADMIN with
   * {@code config:write} skips grant matching, every other actor is checked against grant subject and
   * {@link ScopePolicy}. {@code config:write} alone never grants read access.
   */
  private void authorize(Shape shape, String planId) {
    for (int ordinal = 0; ordinal < shape.targetCount(); ordinal++) {
      TargetRef target = shape.request().targetAt(ordinal);
      try {
        datasetAuthorization.require(shape.request().datasetId(), target.context());
      } catch (AccessDeniedException | IllegalArgumentException e) {
        throw reject(Code.FORBIDDEN, planId, shape.targetCount(), ordinal);
      }
    }
  }

  /** E3 plus plan assembly: resolve, verify identity and versions, then reject normalised duplicate sources. */
  private Plan build(String planId, Shape shape, DatasetView dataset) {
    String policyStamp = results.datasetPolicyStamp(dataset);
    List<TargetPlan> targets = new ArrayList<>();
    Map<String, Integer> sources = new LinkedHashMap<>();
    for (int ordinal = 0; ordinal < shape.targetCount(); ordinal++) {
      TargetPlan target = target(planId, shape, ordinal, policyStamp);
      if (sources.putIfAbsent(sourceKey(target), ordinal) != null)
        throw reject(Code.DUPLICATE_SOURCE, planId, shape.targetCount(), ordinal);
      targets.add(target);
    }
    QuerySnapshot query = new QuerySnapshot(shape.fields(), shape.filters(), shape.sort(), shape.request().limit(),
        shape.stableKey(), shape.dedupKeys());
    Plan draft = new Plan(planId, dataset.id(), dataset.key(), dataset.name(), MultiTargetPlan.STATE_PLANNED,
        MultiTargetPlan.COMPLETENESS_ALL_REQUIRED_FAIL_CLOSED, query, targets, "", Instant.now(),
        shape.request().mode(), shape.request().dedup() == null ? MultiTargetContract.DedupMode.NONE
            : shape.request().dedup());
    return new Plan(draft.planId(), draft.datasetId(), draft.datasetKey(), draft.datasetName(), draft.state(),
        draft.completenessRule(), query, draft.targets(), MultiTargetPlan.digestOf(MultiTargetPlan.canonicalDigestText(draft)),
        draft.createdAt(), draft.mode(), draft.dedup());
  }

  private TargetPlan target(String planId, Shape shape, int ordinal, String policyStamp) {
    TargetRef requested = shape.request().targetAt(ordinal);
    Resolution resolution = resolution(shape, requested, planId, ordinal);
    if (!"RESOLVED".equals(resolution.status()))
      throw reject(Code.NOT_FOUND, planId, shape.targetCount(), ordinal);
    RouteView route = resolution.route();
    BindingView binding = resolution.binding();
    if (route == null || binding == null || route.id() != requested.routeId() || binding.id() != requested.bindingId())
      throw reject(Code.AMBIGUOUS, planId, shape.targetCount(), ordinal);
    List<Filter> enforced = enforcedFilters(resolution, planId, shape, ordinal);
    DataSource connection = connection(binding, planId, shape, ordinal);
    ConnectorType type = connections.settings(connection).databaseType();
    capability(enforced, shape, type, planId, ordinal);
    FrozenVersions versions = versions(shape, requested, resolution, planId, ordinal);
    String targetId = "t" + ordinal + ":route=" + route.id() + ",binding=" + binding.id() + ","
        + MultiTargetContract.contextKey(requested.context());
    return new TargetPlan(ordinal, targetId, route.id(), binding.id(), requested.context(), binding.namespace(),
        binding.object(), enforced, versions, policyStamp, type.name(),
        new Dependency(route.id(), binding.id(), connection.getId(), versions, policyStamp, connection.isEnabled()),
        binding);
  }

  /**
   * Freezes the resolution's enforced conditions. A value shape this slice cannot freeze reliably means the target
   * cannot be planned under the shared contract and rejects that target before any connector interaction; the fixed
   * message never carries the rejected value.
   */
  private static List<Filter> enforcedFilters(Resolution resolution, String planId, Shape shape, int ordinal) {
    try {
      return MultiTargetFilterValues.frozen(resolution.enforcedFilters());
    } catch (IllegalArgumentException e) {
      throw reject(Code.CONTRACT_MISMATCH, planId, shape.targetCount(), ordinal);
    }
  }

  private Resolution resolution(Shape shape, TargetRef requested, String planId, int ordinal) {
    try {
      return routing.resolve(shape.request().datasetId(), requested.context());
    } catch (IllegalStateException e) {
      throw reject(resolutionFailureCode(requested), planId, shape.targetCount(), ordinal);
    } catch (IllegalArgumentException e) {
      throw reject(Code.NOT_FOUND, planId, shape.targetCount(), ordinal);
    }
  }

  /**
   * {@link DatasetRoutingService#resolve} reports both "ambiguous winners" and "binding/connection disabled" as
   * {@link IllegalStateException}; re-check the target the caller named to keep NOT_FOUND and AMBIGUOUS distinct
   * without matching on message text.
   */
  private Code resolutionFailureCode(TargetRef requested) {
    try {
      BindingView binding = catalog.view(catalog.requireBinding(requested.bindingId()));
      if (!binding.enabled()) return Code.NOT_FOUND;
      if (!connections.require(binding.dataSourceId()).isEnabled()) return Code.NOT_FOUND;
      return Code.AMBIGUOUS;
    } catch (IllegalArgumentException | IllegalStateException e) {
      return Code.NOT_FOUND;
    }
  }

  private DataSource connection(BindingView binding, String planId, Shape shape, int ordinal) {
    try {
      DataSource connection = connections.require(binding.dataSourceId());
      if (!connection.isEnabled()) throw reject(Code.NOT_FOUND, planId, shape.targetCount(), ordinal);
      return connection;
    } catch (IllegalArgumentException e) {
      throw reject(Code.NOT_FOUND, planId, shape.targetCount(), ordinal);
    }
  }

  /** The connector must cover the requested filters and sort, enforced conditions included. */
  private void capability(List<Filter> enforced, Shape shape, ConnectorType type, String planId, int ordinal) {
    DataConnector connector;
    try {
      connector = connectors.require(type);
    } catch (IllegalArgumentException e) {
      throw reject(Code.CONTRACT_MISMATCH, planId, shape.targetCount(), ordinal);
    }
    Capability capability = connector.capability();
    List<Filter> predicates = new ArrayList<>(enforced);
    predicates.addAll(shape.filters());
    if (!capability.installed() || (!predicates.isEmpty() && !capability.filtering())
        || (!shape.sort().isEmpty() && !capability.sorting()))
      throw reject(Code.CONTRACT_MISMATCH, planId, shape.targetCount(), ordinal);
  }

  /** Four-version equality against the resolution; drift rejects instead of silently re-binding. */
  private FrozenVersions versions(Shape shape, TargetRef requested, Resolution resolution, String planId, int ordinal) {
    ExpectedVersions expected = requested.expectedVersions();
    Map<String, Long> live = resolution.versions();
    if (!Objects.equals(live.get("dataset"), expected.dataset()) || !Objects.equals(live.get("route"), expected.route())
        || !Objects.equals(live.get("binding"), expected.binding())
        || !Objects.equals(live.get("connection"), expected.connection()))
      throw reject(Code.REBINDED, planId, shape.targetCount(), ordinal);
    return FrozenVersions.of(expected);
  }

  /**
   * Normalised physical source identity, built from the self-delimiting tokens of
   * {@link MultiTargetFilterValues}: connection, namespace, object, the order-insensitive canonical enforced
   * conditions and the four versions. No separator inside a field name, operator or value and no list/text boundary
   * can make two different conditions collide, while candidate order inside an IN list stays irrelevant. The key is
   * used in memory only and never logged, audited or returned.
   */
  private static String sourceKey(TargetPlan target) {
    List<String> enforced = new ArrayList<>();
    for (Filter filter : target.enforcedFilters())
      enforced.add(MultiTargetFilterValues.canonical(filter));
    Collections.sort(enforced);
    FrozenVersions versions = target.versions();
    return MultiTargetFilterValues.token('K',
        MultiTargetFilterValues.token('I', Long.toString(target.dependency().connectionId()))
            + MultiTargetFilterValues.text(target.namespace())
            + MultiTargetFilterValues.text(target.object())
            + String.join("", enforced)
            + MultiTargetFilterValues.token('V', versions.dataset() + "." + versions.route() + "."
                + versions.binding() + "." + versions.connection()));
  }

  /** Validated request plus the copies of the logical query the plan freezes. */
  private record Shape(MultiTargetReadRequest request, List<String> fields, List<Filter> filters, List<Sort> sort,
      List<String> stableKey, List<String> dedupKeys) {
    int targetCount() { return request.targetCount(); }
  }
}
