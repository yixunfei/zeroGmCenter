package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.OTHER_TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadOrigin;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.DatasetDrilldownReceipt;
import com.gmweb.routing.DatasetQueryService;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import com.gmweb.security.TenantContext;
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import com.gmweb.service.FieldPolicyService.ViewSearchDecisions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import org.springframework.transaction.support.TransactionTemplate;

class DatasetPreviewCacheTest {
  private static final String ACTOR = "reader";
  private final ControlledChain chain = new ControlledChain();
  private final PreviewCacheCoordinator coordinator = new PreviewCacheCoordinator(
      new PreviewCacheCoordinator.Settings(256, 60, 64, 32, 100));
  private final DatasetPreviewCache cache = new DatasetPreviewCache(chain.computation,
      new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies), coordinator);
  private final DatasetQueryService service = new DatasetQueryService(chain.planner, chain.access,
      chain.policies, chain.fieldAccess, Optional.of(cache), mock(DatasetDrilldownReceipt.class));

  @BeforeEach void arrange() {
    useIdentity(TENANT, TENANT, ACTOR, ACTOR);
    chain.sourceRows(ACTOR, List.of(Map.of("p_name", "first")));
  }

  @AfterEach void clearContexts() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test void normalPreviewReusesWhilePinnedAndOtherTenantReadFresh() {
    var origin = service.read(42, request(), ACTOR);
    assertThat(origin.rows()).containsExactly(Map.of("name", "first"));
    assertThat(origin.receipt().origin()).isEqualTo(com.gmweb.datasource.DataContract.ReadOrigin.SOURCE);
    chain.sourceRows(ACTOR, List.of(Map.of("p_name", "next")));
    var cached = service.read(42, request(), ACTOR);
    assertThat(cached.rows()).containsExactly(Map.of("name", "first"));
    assertThat(cached.receipt().origin()).isEqualTo(com.gmweb.datasource.DataContract.ReadOrigin.CACHE);
    assertThat(cached.receipt().fetchedAt()).isEqualTo(origin.receipt().fetchedAt());
    assertThat(service.readPinned(42, request(), null, ACTOR).rows()).containsExactly(Map.of("name", "next"));

    useIdentity(OTHER_TENANT, OTHER_TENANT, ACTOR, ACTOR);
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "next"));
    verify(chain.access, times(3)).read(eq(7L), any(), eq(ACTOR));
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  @Test void elasticsearchRevalidatesTheCurrentAliasMappingForEachPreview() {
    var search = new ControlledChain(ConnectorType.ELASTICSEARCH);
    var allowed = new Decision(true, false, null, null);
    doReturn(Map.of("name", new ViewSearchDecisions(allowed, allowed)))
        .when(search.policies).decideViewAndSearch("dataset:42", Set.of("name"));
    var cache = new DatasetPreviewCache(search.computation,
        new PreviewCacheReuseGuard(search.planner, search.fieldAccess, search.policies), coordinator);
    search.sourceRows(ACTOR, List.of(Map.of("p_name", "initial")));
    try (var codec = mockStatic(PreviewCacheValueCodec.class, CALLS_REAL_METHODS)) {
      var result = cache.readIfEligible(42L, request(), ACTOR, false).orElseThrow();
      assertThat(result.rows()).containsExactly(Map.of("name", "initial"));
      assertThat(result.receipt().origin()).isEqualTo(ReadOrigin.SOURCE);
      codec.verifyNoInteractions();
    }
    var drift = new ConnectionFailure();
    doThrow(drift).when(search.access).read(eq(7L), any(), eq(ACTOR));
    assertThatThrownBy(() -> cache.readIfEligible(42L, request(), ACTOR, false)).isSameAs(drift);
    assertThat(coordinator.storeSizeForTest()).isZero();
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  @Test void elasticsearchDiscardsRowsWhenTheFinalPolicySampleChanges() {
    var search = new ControlledChain(ConnectorType.ELASTICSEARCH);
    var allowed = new Decision(true, false, null, null);
    var denied = new Decision(false, false, null, "changed");
    var unchanged = Map.of("name", new ViewSearchDecisions(allowed, allowed));
    doReturn(unchanged, unchanged, Map.of("name", new ViewSearchDecisions(allowed, denied)))
        .when(search.policies).decideViewAndSearch("dataset:42", Set.of("name"));
    var cache = new DatasetPreviewCache(search.computation,
        new PreviewCacheReuseGuard(search.planner, search.fieldAccess, search.policies), coordinator);
    search.sourceRows(ACTOR, List.of(Map.of("p_name", "initial")));

    assertThatThrownBy(() -> cache.readIfEligible(42L, request(), ACTOR, true))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("查询完成后字段策略");
    verify(search.access).read(eq(7L), any(), eq(ACTOR));
    verify(search.policies, times(3)).decideViewAndSearch("dataset:42", Set.of("name"));
    assertThat(coordinator.storeSizeForTest()).isZero();
  }

  @Test void elasticsearchChecksThePolicyOfAnUnprojectedFilterBeforeSourceRead() {
    var search = new ControlledChain(ConnectorType.ELASTICSEARCH);
    doReturn(true).when(search.policies).hasEnabledPolicy("dataset:42", Set.of("name", "level"));
    doReturn(new Decision(false, false, null, "denied"))
        .when(search.policies).decide("dataset:42", "level", Action.SEARCH);
    var cache = new DatasetPreviewCache(search.computation,
        new PreviewCacheReuseGuard(search.planner, search.fieldAccess, search.policies), coordinator);
    var filtered = new PreviewRequest(request().context(), List.of("name"),
        List.of(new Filter("level", Operator.GTE, 10)), List.of(), 10);

    assertThatThrownBy(() -> cache.readIfEligible(42L, filtered, ACTOR, false))
        .isInstanceOf(AccessDeniedException.class).hasMessageContaining("level");
    verify(search.policies).hasEnabledPolicy("dataset:42", Set.of("name", "level"));
    verify(search.access, times(0)).read(eq(7L), any(), eq(ACTOR));
  }

  @Test void manualRefreshReplacesOnlyTheCurrentQueryAfterCheckingAuthorization() {
    service.read(42, request(), ACTOR);
    var currentKey = PreviewCacheCoordinatorFixtures.key(TENANT, ACTOR);
    var otherPublication = PreviewCacheCoordinatorFixtures.storeablePublication("other");
    var other = coordinator.registerOrJoin(TENANT, otherPublication.key()).slot();
    coordinator.decideSuccess(other, otherPublication);
    coordinator.finallyRelease(other);

    var revoked = new AccessDeniedException("revoked");
    doThrow(revoked).doReturn(chain.scoped).when(chain.authorization).requireForPlan(42L, request().context());
    assertThatThrownBy(() -> service.read(42, request(), ACTOR, true)).isSameAs(revoked);
    assertThat(coordinator.lookup(TENANT, currentKey)).isNotNull();

    chain.sourceRows(ACTOR, List.of(Map.of("p_name", "fresh")));
    assertThat(service.read(42, request(), ACTOR, true).rows()).containsExactly(Map.of("name", "fresh"));
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "fresh"));
    assertThat(coordinator.lookup(TENANT, otherPublication.key())).isSameAs(otherPublication);
    verify(chain.access, times(2)).read(eq(7L), any(), eq(ACTOR));
  }

  @Test void mismatchedContextsNeverUseOrPopulateTheCache() {
    service.read(42, request(), ACTOR);
    chain.sourceRows(ACTOR, List.of(Map.of("p_name", "fresh")));
    useIdentity(TENANT, OTHER_TENANT, ACTOR, ACTOR);
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "fresh"));
    useIdentity(TENANT, TENANT, ACTOR, "different");
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "fresh"));
    useIdentity(TENANT, TENANT, ACTOR, null);
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "fresh"));
    useIdentity(TENANT, TENANT, ACTOR, ACTOR);
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "first"));
    assertThat(coordinator.storeSizeForTest()).isOne();
    verify(chain.access, times(4)).read(eq(7L), any(), eq(ACTOR));
  }

  @Test void hitRechecksAuthorizationAndDenialNeverReadsSource() {
    service.read(42, request(), ACTOR);
    var revoked = new AccessDeniedException("revoked after lookup");
    doReturn(chain.scoped).doThrow(revoked).when(chain.authorization).requireForPlan(42L, request().context());

    assertThatThrownBy(() -> service.read(42, request(), ACTOR)).isSameAs(revoked);
    verify(chain.access).read(eq(7L), any(), eq(ACTOR));
  }

  @Test void waiterTimeoutReleasesSeatAndNeverReadsSource() {
    var key = PreviewCacheCoordinatorFixtures.key(TENANT, ACTOR);
    var leader = coordinator.registerOrJoin(TENANT, key).slot();
    try {
      assertThatThrownBy(() -> service.read(42, request(), ACTOR))
          .isInstanceOf(com.gmweb.datasource.SourceReadFailure.class).hasMessageContaining("查询超时");
      assertThat(leader.waiterCount()).isZero();
      verify(chain.access, times(0)).read(eq(7L), any(), eq(ACTOR));
    } finally {
      coordinator.finallyRelease(leader);
    }
  }

  @Test void failingLeaderFreesSlotAndLaterRequestCanStartAgain() {
    var failed = new IllegalStateException("source failure");
    var success = new ReadResult(List.of(), List.of(Map.of("p_name", "recovered")), false, "COMPLETE", 2);
    doThrow(failed).doReturn(success).when(chain.access).read(eq(7L), any(), eq(ACTOR));
    assertThatThrownBy(() -> service.read(42, request(), ACTOR)).isSameAs(failed);
    assertThat(coordinator.activeSlotsForTest()).isZero();
    assertThat(coordinator.storeSizeForTest()).isZero();
    assertThat(service.read(42, request(), ACTOR).rows()).containsExactly(Map.of("name", "recovered"));
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  @Test void committedManagementChangeInvalidatesOnlyItsTenantAndPreventsOldPublication() {
    service.read(42, request(), ACTOR);
    useIdentity(OTHER_TENANT, OTHER_TENANT, ACTOR, ACTOR);
    service.read(42, request(), ACTOR);
    var oldKey = PreviewCacheCoordinatorFixtures.key(TENANT, "pending");
    chain.sourceRows("pending", List.of(Map.of("p_name", "old attempt")));
    var old = coordinator.registerOrJoin(TENANT, oldKey).slot();
    var oldPublication = chain.publish(TENANT, "pending");

    var database = new JdbcDataSource();
    database.setURL("jdbc:h2:mem:preview-cache-invalidation");
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
    try (var context = new AnnotationConfigApplicationContext()) {
      TestPropertyValues.of("app.data-platform.preview-cache.enabled=true").applyTo(context);
      context.registerBean(DatasetPreviewCache.class, () -> cache);
      context.registerBean(TransactionalEventListenerFactory.class);
      context.refresh();

      transaction.executeWithoutResult(status -> {
        context.publishEvent(new PreviewCacheDependenciesChanged(TENANT));
        status.setRollbackOnly();
      });
      assertThat(coordinator.storeSizeForTest()).isEqualTo(2);
      assertThat(old.state()).isEqualTo(PreviewCacheCoordinator.SlotState.PENDING);

      transaction.executeWithoutResult(status -> {
        context.publishEvent(new PreviewCacheDependenciesChanged(TENANT));
        assertThat(coordinator.storeSizeForTest()).isEqualTo(2);
      });
      assertThat(coordinator.lookup(TENANT, PreviewCacheCoordinatorFixtures.key(TENANT, ACTOR))).isNull();
      assertThat(coordinator.lookup(OTHER_TENANT, PreviewCacheCoordinatorFixtures.key(OTHER_TENANT, ACTOR))).isNotNull();
      assertThat(old.state()).isEqualTo(PreviewCacheCoordinator.SlotState.INVALIDATED);
      assertThat(coordinator.decideSuccess(old, oldPublication)).isFalse();
      assertThat(coordinator.activeSlotsForTest()).isOne();

      context.publishEvent(new PreviewCacheDependenciesChanged(OTHER_TENANT));
      assertThat(coordinator.storeSizeForTest()).isZero();
    } finally {
      coordinator.finallyRelease(old);
    }
  }

  private static void useIdentity(long tenant, long authenticatedTenant, String actor, String contextActor) {
    var authentication = UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of());
    authentication.setDetails(authenticatedTenant);
    SecurityContextHolder.getContext().setAuthentication(authentication);
    TenantContext.set(tenant);
    TenantContext.setActor(contextActor);
  }
}
