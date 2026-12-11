package com.gmweb.routing;

import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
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
 * Read-phase dependency review of one frozen multi-target plan (H05-MULTI-TARGET-READ-EXECUTION R2, design r6 §1.5).
 *
 * <p>This guard only <em>compares</em>. It re-reads the live catalogue and re-resolves the named target, then compares
 * the answer with the frozen {@link Plan}: it never replaces the plan, never asks {@link MultiTargetPlanner} to plan
 * again (no new plan id, no second planning audit) and never calls {@code fields} a second time. Re-resolving for a
 * comparison is not re-selecting the target: a live answer that no longer matches the frozen identity, versions,
 * enabling flags, enforced scope or policy stamp rejects the whole batch instead of continuing the old request.
 *
 * <p>Compared facts per target: the four frozen versions (dataset, route, binding, connection), the named route and
 * binding identity and the resolution winner, registration and connection enabling, the binding's connection target,
 * the enforced scope conditions, the dataset policy stamp, and the caller's {@code query:read} plus dataset-context
 * grant. {@link DatasetAuthorization#require} keeps its accepted semantics, ADMIN short circuit included.</p>
 *
 * <p>Two stable codes carry the outcome: an identity, version, enabling, winner, scope or policy-stamp drift fails the
 * plan with {@link Code#REBINDED}; a missing or revoked read authorisation fails it with {@link Code#REVOKED}. Both
 * live at the same priority and identity is compared before authorisation, so a target that changed both reports the
 * binding drift. A batch that was not committed yet is refused; a batch already handed to the caller is never
 * retracted.</p>
 */
final class MultiTargetDependencyGuard {
  private final Plan plan;
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routing;
  private final DatasetResultMapper results;
  private final DataConnectionService connections;
  private final DatasetAuthorization datasetAuthorization;
  private final AuthorizationService authorization;

  MultiTargetDependencyGuard(Plan plan, DatasetCatalogService catalog, DatasetRoutingService routing,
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

  /** Final gate: every dependency of the plan, closed and never-opened targets included. */
  void verifyAll() {
    for (TargetPlan target : plan.targets()) verify(target);
  }

  /**
   * One target's live facts against its frozen dependency; a drift raises a stable plan-level rejection.
   *
   * <p>H05-READ-GUARD-01 (R3): every comparison below keeps its own stable code (an unreadable catalogue, resolution,
   * connection or policy stamp is that target's binding drift; a missing or revoked grant is {@link Code#REVOKED}).
   * The only thing normalized here is an unexpected ordinary runtime failure that escaped a stage: it stays an
   * ordinary execution failure - never a revocation and never a binding drift the source never proved - but it keeps
   * <em>this</em> target's ordinal, so a final review that fails on the third target never reports a plan-level
   * failure without the target it really failed on. An existing {@link MultiTargetRejection} is re-thrown untouched.</p>
   */
  void verify(TargetPlan target) {
    try {
      compare(target);
    } catch (MultiTargetRejection rejection) {
      throw rejection;
    } catch (RuntimeException failure) {
      throw failed(target.ordinal(), failure);
    }
  }

  /** The frozen-versus-live comparison of one target; the caller owns the failure normalization of this stage. */
  private void compare(TargetPlan target) {
    int ordinal = target.ordinal();
    DatasetView live = dataset(ordinal);
    if (live.version() != target.versions().dataset()) throw drift(ordinal, null);
    if (!stamp(live, target, ordinal)) throw drift(ordinal, null);
    Resolution resolution = resolution(target, ordinal);
    RouteView route = resolution.route();
    BindingView binding = resolution.binding();
    // The named identity and the resolution winner must still be the frozen pair; a different winner is not re-bound.
    if (route.id() != target.routeId() || binding.id() != target.bindingId()) throw drift(ordinal, null);
    if (!route.enabled() || !binding.enabled()) throw drift(ordinal, null);
    if (route.version() != target.versions().route() || binding.version() != target.versions().binding())
      throw drift(ordinal, null);
    if (!binding.namespace().equals(target.namespace()) || !binding.object().equals(target.object()))
      throw drift(ordinal, null);
    if (binding.dataSourceId() != target.dependency().connectionId()) throw drift(ordinal, null);
    if (!enforced(target, resolution.enforcedFilters())) throw drift(ordinal, null);
    connection(target, ordinal);
    authorize(target, ordinal);
  }

  /** The live dataset row and its caller-visible view; an unreadable dataset is a binding drift, never a retry. */
  private DatasetView dataset(int ordinal) {
    try {
      return catalog.view(catalog.require(plan.datasetId()));
    } catch (RuntimeException failure) {
      throw drift(ordinal, failure);
    }
  }

  /** The field-policy fingerprint must still equal the frozen stamp; a change is never silently re-applied. */
  private boolean stamp(DatasetView live, TargetPlan target, int ordinal) {
    try {
      return target.policyStamp().equals(results.datasetPolicyStamp(live));
    } catch (RuntimeException failure) {
      throw drift(ordinal, failure);
    }
  }

  /**
   * The live resolution of the very context the plan froze. A missing winner, a repeated winner (ambiguity), a
   * disabled registration or connection all surface here as the stable binding drift, because the frozen request
   * cannot be served by the live configuration any more.
   */
  private Resolution resolution(TargetPlan target, int ordinal) {
    Resolution resolution;
    try {
      Context context = target.context();
      resolution = routing.resolve(plan.datasetId(), context);
    } catch (RuntimeException failure) {
      throw drift(ordinal, failure);
    }
    if (resolution == null || !"RESOLVED".equals(resolution.status()) || resolution.route() == null
        || resolution.binding() == null)
      throw drift(ordinal, null);
    return resolution;
  }

  /** The live connection of the frozen dependency: it must still exist, stay enabled and keep its version. */
  private void connection(TargetPlan target, int ordinal) {
    DataSource source;
    try {
      source = connections.require(target.dependency().connectionId());
    } catch (RuntimeException failure) {
      throw drift(ordinal, failure);
    }
    if (!source.isEnabled() || source.getConfigVersion() != target.versions().connection())
      throw drift(ordinal, null);
  }

  /**
   * The enforced scope conditions are compared as the plan's own canonical, order-insensitive tokens, so the
   * comparison can never be fooled by a re-ordered or re-shaped IN candidate list.
   */
  private static boolean enforced(TargetPlan target, List<Filter> live) {
    if (live == null) return false;
    return canonical(target.enforcedFilters()).equals(canonical(live));
  }

  private static List<String> canonical(List<Filter> filters) {
    List<String> tokens = new ArrayList<>();
    for (Filter filter : filters) tokens.add(MultiTargetFilterValues.canonical(filter));
    Collections.sort(tokens);
    return tokens;
  }

  /**
   * {@code query:read} and the dataset-context grant, with the accepted ADMIN short circuit unchanged. A missing or
   * revoked authorisation keeps its own stable code, and the runtime failures of the stores these two calls read are
   * not denials and are never re-labelled as one: the grant can no longer be <em>checked</em>, so the failure stays an
   * ordinary execution failure of this target (the runner's execution boundary turns it into
   * {@link Code#SOURCE_FAILED}) instead of claiming a revocation or a binding drift the source never showed.
   */
  private void authorize(TargetPlan target, int ordinal) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null)
      throw MultiTargetRejection.of(Code.REVOKED, plan.planId(), plan.targetCount(), ordinal);
    try {
      authorization.require(authentication, "query:read");
      datasetAuthorization.require(plan.datasetId(), target.context());
    } catch (AccessDeniedException | IllegalArgumentException denied) {
      throw MultiTargetRejection.of(Code.REVOKED, plan.planId(), plan.targetCount(), ordinal);
    }
  }

  /** The fixed rebind rejection of one target; the sanitized message never carries physical detail. */
  private MultiTargetRejection drift(int ordinal, Throwable cause) {
    MultiTargetRejection rejection =
        MultiTargetRejection.of(Code.REBINDED, plan.planId(), plan.targetCount(), ordinal);
    if (cause != null) rejection.initCause(cause);
    return rejection;
  }

  /** The ordinary execution failure of one target: stable source-failure code, this target's ordinal, cause kept. */
  private MultiTargetRejection failed(int ordinal, Throwable cause) {
    MultiTargetRejection rejection =
        MultiTargetRejection.of(Code.SOURCE_FAILED, plan.planId(), plan.targetCount(), ordinal);
    if (cause != null) rejection.initCause(cause);
    return rejection;
  }
}
