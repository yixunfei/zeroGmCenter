package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetPlan.Dependency;
import com.gmweb.routing.MultiTargetPlan.FrozenVersions;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.QuerySnapshot;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.security.AuthorizationService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Narrow tests of the read-phase dependency comparison (H05-READ-DEPENDENCY-01). Every case changes exactly one live
 * fact of the catalogue or the resolution and asserts that the frozen plan is refused instead of being silently
 * re-bound; the positive cases assert that an unchanged dependency passes and that the comparison stays a
 * comparison: no new plan, no second {@code fields} call, no target re-selection.
 */
class MultiTargetDependencyGuardTest {
  private static final long DATASET_ID = 7L;
  private static final long CONNECTION_ID = 101L;
  private static final long OTHER_CONNECTION_ID = 202L;
  private static final long ROUTE_ID = 21L;
  private static final long BINDING_ID = 1L;
  private static final long DATASET_VERSION = 30L;
  private static final long ROUTE_VERSION = 31L;
  private static final long BINDING_VERSION = 32L;
  private static final long CONNECTION_VERSION = 40L;
  private static final String POLICY_STAMP = "policy-stamp-v1";
  private static final String NAMESPACE = "live";
  private static final String OBJECT = "player_s0";
  private static final Context CONTEXT = new Context(5L, "cn", "all", null);

  private final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
  private final DatasetRoutingService routing = mock(DatasetRoutingService.class);
  private final DatasetResultMapper results = mock(DatasetResultMapper.class);
  private final DataConnectionService connections = mock(DataConnectionService.class);
  private final DatasetAuthorization datasetAuthorization = mock(DatasetAuthorization.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);

  @BeforeEach void setUp() {
    SecurityContextHolder.getContext().setAuthentication(
        new TestingAuthenticationToken("operator", "n/a", "query:read"));
    doNothing().when(authorization).require(any(), anyString());
    doNothing().when(datasetAuthorization).require(anyLong(), any());
    when(catalog.require(DATASET_ID)).thenReturn(dataset());
    when(catalog.view(any(Dataset.class))).thenReturn(datasetView(DATASET_VERSION));
    when(results.datasetPolicyStamp(any())).thenReturn(POLICY_STAMP);
    when(connections.require(CONNECTION_ID)).thenReturn(connection(CONNECTION_VERSION, true));
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, List.of()), List.of()));
  }

  private MultiTargetDependencyGuard guard(Plan plan) {
    return new MultiTargetDependencyGuard(plan, catalog, routing, results, connections, datasetAuthorization,
        authorization);
  }

  private static Dataset dataset() {
    Dataset dataset = new Dataset();
    dataset.setId(DATASET_ID);
    dataset.setGameId(5L);
    dataset.setVersion(DATASET_VERSION);
    return dataset;
  }

  private static DatasetView datasetView(long version) {
    return new DatasetView(DATASET_ID, 5L, "players", "players", List.of(), version);
  }

  private static RouteView route(long id, long version, boolean enabled) {
    return new RouteView(id, DATASET_ID, BINDING_ID, "r0", null, 0, enabled, version);
  }

  private static BindingView binding(long id, long dataSourceId, long version, boolean enabled, List<Filter> fixed) {
    return new BindingView(id, DATASET_ID, dataSourceId, "b0", NAMESPACE, OBJECT,
        List.of(new FieldMapping("player_id", "pid0")), fixed, List.of(), Distribution.DEDICATED_OBJECT, enabled,
        version, null, null, null);
  }

  private static Resolution resolved(RouteView route, BindingView binding, List<Filter> enforced) {
    return new Resolution("RESOLVED", route, binding, List.of(), enforced,
        Map.of("dataset", DATASET_VERSION, "route", route.version(), "binding", binding.version(),
            "connection", CONNECTION_VERSION));
  }

  private static DataSource connection(long version, boolean enabled) {
    DataSource source = new DataSource();
    source.setConfigVersion(version);
    source.setEnabled(enabled);
    return source;
  }

  /** One frozen target whose enforced scope is {@code frozenEnforced}; the plan holds exactly this one target. */
  private static Plan plan(List<Filter> frozenEnforced) {
    BindingView frozenBinding = binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, frozenEnforced);
    FrozenVersions versions =
        new FrozenVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    TargetPlan target = new TargetPlan(0, "t0", ROUTE_ID, BINDING_ID, CONTEXT, NAMESPACE, OBJECT, frozenEnforced,
        versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_ID, BINDING_ID, CONNECTION_ID, versions, POLICY_STAMP, true), frozenBinding);
    return new Plan("mtp-guard", DATASET_ID, "players", "players", "PLANNED", "ALL_REQUIRED_FAIL_CLOSED",
        new QuerySnapshot(List.of("player_id"), List.of(), List.of(), 2), List.of(target), "digest", Instant.EPOCH);
  }

  private static Plan plan() {
    return plan(List.of());
  }

  private void expectRefused(Plan plan, Code code) {
    assertThatThrownBy(() -> guard(plan).verify(plan.targets().get(0)))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(code);
          assertThat(rejection.failedOrdinal()).isZero();
          assertThat(rejection.getMessage()).doesNotContain(NAMESPACE, OBJECT, "pid0");
        });
  }

  @Test void anUnchangedDependencyIsComparedAndPasses() {
    Plan plan = plan();

    guard(plan).verify(plan.targets().get(0));

    verify(catalog).require(DATASET_ID);
    verify(results).datasetPolicyStamp(any());
    verify(routing).resolve(DATASET_ID, CONTEXT);
    verify(connections).require(CONNECTION_ID);
    verify(authorization, times(1)).require(any(), anyString());
    verify(datasetAuthorization, times(1)).require(DATASET_ID, CONTEXT);
  }

  @Test void datasetVersionDriftIsRefused() {
    Plan plan = plan();
    when(catalog.view(any(Dataset.class))).thenReturn(datasetView(DATASET_VERSION + 1));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void routeVersionDriftIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION + 1, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, List.of()), List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void bindingVersionDriftIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION + 1, true, List.of()), List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void connectionVersionDriftIsRefused() {
    Plan plan = plan();
    when(connections.require(CONNECTION_ID)).thenReturn(connection(CONNECTION_VERSION + 1, true));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aDisabledConnectionIsRefused() {
    Plan plan = plan();
    when(connections.require(CONNECTION_ID)).thenReturn(connection(CONNECTION_VERSION, false));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aDisabledBindingIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, false, List.of()), List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aDisabledRouteIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, false),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, List.of()), List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aDifferentResolutionWinnerIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID + 1, ROUTE_VERSION, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, List.of()), List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void anAmbiguousOrUnresolvedTargetIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenThrow(new IllegalStateException("路由存在歧义，已阻止读取"));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aResolutionWithoutAWinnerIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT))
        .thenReturn(new Resolution("NO_MATCH", null, null, List.of(), List.of(), Map.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aBindingRepointedToAnotherConnectionIsRefused() {
    Plan plan = plan();
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true),
        binding(BINDING_ID, OTHER_CONNECTION_ID, BINDING_VERSION, true, List.of()), List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aBindingThatNowPointsAtAnotherObjectIsRefused() {
    Plan plan = plan();
    BindingView moved = new BindingView(BINDING_ID, DATASET_ID, CONNECTION_ID, "b0", NAMESPACE, "player_s9",
        List.of(new FieldMapping("player_id", "pid0")), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true,
        BINDING_VERSION, null, null, null);
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true), moved, List.of()));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aChangedEnforcedScopeIsRefused() {
    Plan plan = plan(List.of(new Filter("server_id", Operator.EQ, "1")));
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, List.of()), List.of(new Filter("server_id",
            Operator.EQ, "2"))));

    expectRefused(plan, Code.REBINDED);
  }

  @Test void anEnforcedScopeOfTheSameConditionsInAnotherOrderIsNotADrift() {
    Plan plan = plan(List.of(new Filter("server_id", Operator.EQ, "1"), new Filter("zone_id", Operator.EQ, "7")));
    when(routing.resolve(DATASET_ID, CONTEXT)).thenReturn(resolved(route(ROUTE_ID, ROUTE_VERSION, true),
        binding(BINDING_ID, CONNECTION_ID, BINDING_VERSION, true, List.of()),
        List.of(new Filter("zone_id", Operator.EQ, "7"), new Filter("server_id", Operator.EQ, "1"))));

    guard(plan).verify(plan.targets().get(0));
  }

  @Test void aChangedPolicyStampIsRefused() {
    Plan plan = plan();
    when(results.datasetPolicyStamp(any())).thenReturn("policy-stamp-v2");

    expectRefused(plan, Code.REBINDED);
  }

  @Test void aRevokedDatasetGrantIsItsOwnStableCode() {
    Plan plan = plan();
    doThrow(new AccessDeniedException("revoked")).when(datasetAuthorization).require(anyLong(), any());

    expectRefused(plan, Code.REVOKED);
  }

  @Test void aMissingQueryReadPermissionIsItsOwnStableCode() {
    Plan plan = plan();
    doThrow(new AccessDeniedException("no query:read")).when(authorization).require(any(), anyString());

    expectRefused(plan, Code.REVOKED);
  }

  /**
   * H05-READ-GUARD-01 (R3): the authorisation comparison itself can fail on its repository. That is neither a
   * denial nor a drift the source proved, so it is refused as this target's ordinary execution failure with the
   * original cause kept for internal triage and the caller-visible message left as the fixed safe one.
   */
  @Test void anAuthorizationStoreFailureIsRefusedAsThisTargetsExecutionFailure() {
    Plan plan = plan();
    doThrow(new DataAccessResourceFailureException("controlled authorization store failure"))
        .when(datasetAuthorization).require(anyLong(), any());

    assertThatThrownBy(() -> guard(plan).verify(plan.targets().get(0)))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.SOURCE_FAILED);
          assertThat(rejection.failedOrdinal()).isZero();
          assertThat(rejection.getMessage()).doesNotContain(NAMESPACE, OBJECT, "pid0", "store failure");
          assertThat(rejection).hasCauseInstanceOf(DataAccessResourceFailureException.class);
        });
  }

  @Test void verifyAllReviewsEveryTargetOfThePlanIncludingTheOnesNeverOpened() {
    Plan single = plan();
    TargetPlan first = single.targets().get(0);
    TargetPlan second = new TargetPlan(1, "t1", ROUTE_ID + 1, BINDING_ID + 1, CONTEXT, NAMESPACE, OBJECT, List.of(),
        first.versions(), POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_ID + 1, BINDING_ID + 1, CONNECTION_ID, first.versions(), POLICY_STAMP, true),
        binding(BINDING_ID + 1, CONNECTION_ID, BINDING_VERSION, true, List.of()));
    Plan twoTargets = new Plan(single.planId(), single.datasetId(), single.datasetKey(), single.datasetName(),
        single.state(), single.completenessRule(), single.query(), List.of(first, second), single.auditDigest(),
        single.createdAt());

    MultiTargetDependencyGuard guard = guard(twoTargets);
    assertThatThrownBy(guard::verifyAll)
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.REBINDED);
          assertThat(rejection.failedOrdinal()).isEqualTo(1);
        });
  }
}
