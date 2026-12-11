package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.ScopeColumn;
import com.gmweb.routing.RoutingContract.ScopeValue;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PreviewCacheResolvedScopeTest {
  private static final String SUBJECT = "reader";

  @Test void zoneRenameChangesKeyAtTheSameContextAndConfigurationVersions() {
    var chain = chain();
    var before = chain.publish(TENANT, SUBJECT);
    resolveZoneName(chain, "renamed");
    var after = chain.publish(TENANT, SUBJECT);

    assertThat(before.stamp()).isEqualTo(after.stamp());
    assertThat(before.policySnapshot().sameAs(after.policySnapshot())).isTrue();
    assertThat(before.key()).isNotEqualTo(after.key());
  }

  @Test void zoneRenameBetweenPlanAndCompletionRefusesPublication() {
    var chain = chain();
    var frame = chain.computation.begin(42L, request(), SUBJECT);
    resolveZoneName(chain, "renamed");

    assertThatThrownBy(() -> chain.computation.complete(frame))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("范围");
  }

  @Test void zoneRenameDuringHitRecheckRefusesOldResult() {
    var chain = chain();
    var candidate = chain.publish(TENANT, SUBJECT);
    var frame = chain.computation.begin(42L, request(), SUBJECT);
    var guard = new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
    assertThat(guard.review(TENANT, SUBJECT, frame, candidate).toResponse().rows()).hasSize(1);
    resolveZoneName(chain, "renamed");

    assertThatThrownBy(() -> guard.review(TENANT, SUBJECT, frame, candidate))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("复核");
  }

  private static ControlledChain chain() {
    var chain = new ControlledChain();
    chain.sourceRows(SUBJECT, List.of(Map.of("p_name", "player")));
    resolveZoneName(chain, "original");
    return chain;
  }

  private static void resolveZoneName(ControlledChain chain, String value) {
    var initial = PreviewCacheCoordinatorFixtures.resolvedForTest();
    var base = initial.binding();
    var fixed = new Filter("p_enabled", Operator.EQ, true);
    var scoped = new BindingView(base.id(), base.datasetId(), base.dataSourceId(), base.name(),
        base.namespace(), base.object(), base.mapping(), List.of(fixed),
        List.of(new ScopeColumn(ScopeValue.ZONE_NAME, "p_zone")), Distribution.SHARED_OBJECT,
        true, base.version(), null);
    when(chain.routing.resolveForPlan(chain.scoped)).thenReturn(chain.planned(new Resolution(initial.status(),
        initial.route(), scoped, List.of(), List.of(fixed, new Filter("p_zone", Operator.EQ, value)),
        initial.versions())));
  }
}
