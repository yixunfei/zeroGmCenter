package com.gmweb.routing;

import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.model.DataSource;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinDescribeFailure.Code;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.security.AuthorizationService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Describe-time dependency review of one frozen join plan side
 * (H06-BOUNDED-JOIN-DESCRIBE-IMPLEMENTATION R1, design R3 §5.1).
 *
 * <p>This guard only <em>compares</em>. It re-reads the live catalogue, re-resolves the frozen context and reads the
 * live connection, then compares the answer with the frozen {@link SidePlan}: it never re-plans, never asks
 * {@link JoinPlanner} for a new plan, never replaces a frozen fact and never calls {@code fields} itself. Re-resolving
 * for a comparison is not re-selecting the source - a live answer that no longer matches the frozen identity, versions,
 * enabling flags, enforced scope or policy stamp refuses the stage instead of continuing the old request.</p>
 *
 * <p>It exists because the accepted H05 guard is typed to {@code MultiTargetPlan.Plan}; the shared ports it reads
 * ({@link DatasetCatalogService}, {@link DatasetRoutingService}, {@link DatasetResultMapper},
 * {@link DataConnectionService}, {@link DatasetAuthorization}, {@link AuthorizationService}) are the same ports with
 * the same semantics, and {@link DatasetAuthorization#require} keeps its ADMIN short circuit unchanged. The
 * comparison itself is the {@link MultiTargetDependencyGuard} rule set over this slice's own frozen record.</p>
 *
 * <p>Two stable codes carry identity facts and two carry the rest, and they never substitute for one another: an
 * identity, version, enabling, winner, scope or policy-stamp <em>mismatch</em> is {@link Code#REBINDED} and a missing
 * or revoked authorisation is {@link Code#REVOKED}. An ordinary runtime failure of a store is neither: when a live
 * fact can no longer be <em>read</em>, the grant, the catalogue, the resolution, the policy stamp or the connection
 * service being unavailable is reported as this side's {@link Code#SOURCE_FAILED}, never as a revocation or a drift
 * the source never showed (design R3 §5.1 / §5.4). Only a read that answered and disagreed produces a drift.</p>
 */
final class JoinDependencyGuard {
  /**
   * What one successful review read: the live dataset row whose version equals the frozen one - the only place the
   * describe stage reads a logical field type from - and the live connection configuration version it compared.
   */
  record Verified(DatasetView dataset, long connectionVersion) {}

  private final Plan plan;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetResultMapper results;
  private final DataConnectionService connections;
  private final DatasetAuthorization datasetAuthorization;
  private final AuthorizationService authorization;

  JoinDependencyGuard(Plan plan, DatasetCatalogService catalog, DatasetRoutingService routing,
      DatasetResultMapper results, DataConnectionService connections, DatasetAuthorization datasetAuthorization,
      AuthorizationService authorization) {
    this.plan = plan;
    this.catalog = catalog;
    this.routing = routing;
    this.results = results;
    this.connections = connections;
    this.datasetAuthorization = datasetAuthorization;
    this.authorization = authorization;
  }

  /**
   * Reviews one side's live facts against its frozen dependency. An existing {@link JoinDescribeFailure} keeps its own
   * code; every other ordinary runtime failure that escaped a read is this side's ordinary source failure, so an
   * unavailable catalogue, resolution, policy or connection service is never published as a revocation or a re-bind.
   */
  Verified verify(Side side) {
    SidePlan frozen = plan.side(side);
    try {
      return compare(frozen);
    } catch (JoinDescribeFailure failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw failed(frozen.side(), failure);
    }
  }

  /** The frozen-versus-live comparison of one side; the caller owns the failure normalization of this stage. */
  private Verified compare(SidePlan frozen) {
    Side side = frozen.side();
    DatasetView live = catalog.view(catalog.require(frozen.datasetId()));
    if (live == null || live.version() != frozen.dependency().versions().dataset()) throw drift(side, null);
    if (!stamp(live, frozen)) throw drift(side, null);
    Resolution resolution = resolution(frozen);
    RouteView route = resolution.route();
    BindingView binding = resolution.binding();
    // The named identity and the resolution winner must still be the frozen pair; a different winner is not re-bound.
    if (route.id() != frozen.dependency().routeId() || binding.id() != frozen.dependency().bindingId())
      throw drift(side, null);
    if (!route.enabled() || !binding.enabled()) throw drift(side, null);
    if (route.version() != frozen.dependency().versions().route()
        || binding.version() != frozen.dependency().versions().binding()) throw drift(side, null);
    if (!binding.namespace().equals(frozen.namespace()) || !binding.object().equals(frozen.object()))
      throw drift(side, null);
    if (binding.dataSourceId() != frozen.dependency().connectionId()) throw drift(side, null);
    if (!enforced(frozen, resolution.enforcedFilters())) throw drift(side, null);
    long connectionVersion = connection(frozen);
    authorize(frozen);
    return new Verified(live, connectionVersion);
  }

  /** The field-policy fingerprint must still equal the frozen stamp; a change is never silently re-applied. */
  private boolean stamp(DatasetView live, SidePlan frozen) {
    return frozen.dependency().policyStamp().equals(results.datasetPolicyStamp(live));
  }

  /**
   * The live resolution of the very context the plan froze. A missing winner, a repeated winner (ambiguity) or a
   * disabled registration surfaces here as the stable binding drift, because the frozen request can no longer be
   * served by the live configuration; a resolution service that cannot answer at all is not a drift and escapes as an
   * ordinary failure.
   */
  private Resolution resolution(SidePlan frozen) {
    Resolution resolution = routing.resolve(frozen.datasetId(), frozen.context());
    if (resolution == null || !"RESOLVED".equals(resolution.status()) || resolution.route() == null
        || resolution.binding() == null) throw drift(frozen.side(), null);
    return resolution;
  }

  /** The live connection of the frozen dependency: it must still exist, stay enabled and keep its version. */
  private long connection(SidePlan frozen) {
    DataSource source = connections.require(frozen.dependency().connectionId());
    if (source == null || !source.isEnabled() || source.getConfigVersion() != frozen.dependency().versions().connection())
      throw drift(frozen.side(), null);
    return source.getConfigVersion();
  }

  /**
   * The enforced scope conditions are compared as the plan's own canonical, order-insensitive tokens, so the comparison
   * can never be fooled by a re-ordered or re-shaped {@code IN} candidate list.
   */
  private static boolean enforced(SidePlan frozen, List<Filter> live) {
    if (live == null) return false;
    return canonical(frozen.enforcedFilters()).equals(canonical(live));
  }

  private static List<String> canonical(List<Filter> filters) {
    List<String> tokens = new ArrayList<>();
    if (filters != null) for (Filter filter : filters) tokens.add(MultiTargetFilterValues.canonical(filter));
    Collections.sort(tokens);
    return tokens;
  }

  /**
   * {@code query:read} and the dataset-context grant, with the accepted ADMIN short circuit unchanged. A missing or
   * revoked authorisation keeps its own stable code, and a runtime failure of the stores these two calls read is not a
   * denial and is never re-labelled as one: the grant can no longer be checked, so the failure stays this side's
   * ordinary source failure instead of claiming a revocation the source never showed.
   */
  private void authorize(SidePlan frozen) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) throw revoked(frozen.side(), null);
    try {
      authorization.require(authentication, "query:read");
      datasetAuthorization.require(frozen.datasetId(), frozen.context());
    } catch (AccessDeniedException | IllegalArgumentException denied) {
      throw revoked(frozen.side(), denied);
    } catch (RuntimeException failure) {
      throw failed(frozen.side(), failure);
    }
  }

  /** The fixed drift refusal of one side; the sanitized message never carries physical detail. */
  private static JoinDescribeFailure drift(Side side, Throwable cause) {
    return JoinDescribeFailure.of(Code.REBINDED, "", side, 0, 0, 0, 0, List.of(), cause);
  }

  /** The fixed revocation refusal of one side. */
  private static JoinDescribeFailure revoked(Side side, Throwable cause) {
    return JoinDescribeFailure.of(Code.REVOKED, "", side, 0, 0, 0, 0, List.of(), cause);
  }

  /** The ordinary source failure of one side: stable code, this side, cause kept. */
  private static JoinDescribeFailure failed(Side side, Throwable cause) {
    return JoinDescribeFailure.of(Code.SOURCE_FAILED, "", side, 0, 0, 0, 0, List.of(), cause);
  }
}
