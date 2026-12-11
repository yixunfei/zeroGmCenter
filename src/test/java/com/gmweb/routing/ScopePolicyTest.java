package com.gmweb.routing;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.gmweb.routing.ScopePolicy.*;
import static org.assertj.core.api.Assertions.*;

class ScopePolicyTest {
  private ScopePolicy exact(Dimension dimension, String value) {
    return new ScopePolicy(Map.of(dimension, new Selector(Mode.EXACT, value)));
  }
  @Test void absenceIsDistinctFromWildcardAndExact() {
    ScopePolicy wildcard = new ScopePolicy(Map.of());
    ScopePolicy unscoped = new ScopePolicy(Map.of(Dimension.ZONE, new Selector(Mode.UNSCOPED, null)));
    ScopePolicy zone = exact(Dimension.ZONE, "12");
    assertThat(wildcard.matches(Map.of())).isTrue();
    assertThat(unscoped.matches(Map.of())).isTrue();
    assertThat(unscoped.matches(Map.of(Dimension.ZONE, "12"))).isFalse();
    assertThat(zone.matches(Map.of())).isFalse();
    assertThat(zone.moreSpecificThan(wildcard)).isTrue();
    assertThat(zone.overlaps(unscoped)).isFalse();
  }
  @Test void independentAxesOverlapWithoutHavingImplicitPriority() {
    ScopePolicy region = exact(Dimension.REGION, "asia");
    ScopePolicy channel = exact(Dimension.CHANNEL, "steam");
    assertThat(region.overlaps(channel)).isTrue();
    assertThat(region.moreSpecificThan(channel)).isFalse();
    assertThat(channel.moreSpecificThan(region)).isFalse();
    ScopePolicy intersection = new ScopePolicy(Map.of(Dimension.REGION, new Selector(Mode.EXACT, "asia"), Dimension.CHANNEL, new Selector(Mode.EXACT, "steam")));
    assertThat(intersection.moreSpecificThan(region)).isTrue();
    assertThat(intersection.moreSpecificThan(channel)).isTrue();
  }
  @Test void exactSelectorsRequireExplicitValues() {
    assertThatThrownBy(() -> new Selector(Mode.EXACT, "")).isInstanceOf(IllegalArgumentException.class);
    assertThat(exact(Dimension.ZONE, "1").overlaps(exact(Dimension.ZONE, "2"))).isFalse();
  }
}
