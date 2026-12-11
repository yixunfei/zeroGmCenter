package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.resolvedForTest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingJson;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Real persisted-filter shape: each prepare gets fresh JSON material, like catalog.view. */
class PreviewCachePublicationReviewV02Test {
  @Test
  void physicalFixedInCandidatesMustNotChangeThePublishedQuery() {
    assertOriginalResult("physical");
  }

  @Test
  void bindingFixedInCandidatesMustNotChangeThePublishedQuery() {
    assertOriginalResult("binding");
  }

  @Test
  void unchangedFixedInFilterAndFreshConsumerRemainValid() {
    assertOriginalResult("none");
  }

  private static void assertOriginalResult(String mutation) {
    ControlledChain chain = new ControlledChain();
    when(chain.routing.resolveForPlan(any())).thenAnswer(call -> chain.planned(freshResolution()));
    when(chain.access.read(anyLong(), any(), anyString())).thenAnswer(call -> {
      ReadRequest physical = call.getArgument(1);
      QuerySafety.validate(physical, List.of(new Field("p_name", ValueType.STRING, true)));
      String selected = (String) ((List<?>) physical.filters().get(0).value()).get(0);
      return new ReadResult(List.of(), List.of(Map.of("p_name", selected)), false, "COMPLETE", 0L);
    });
    var frame = chain.computation.begin(42L, request(), "owner");
    var key = PreviewCacheKey.canonical(TENANT, "owner", frame.planA().summary().stamp(),
        frame.request(), frame.planA().dataset(), frame.snapshotA());
    var coordinator = new PreviewCacheCoordinator(PreviewCacheCoordinator.Settings.defaults(), () -> 1000L);
    var slot = coordinator.registerOrJoin(TENANT, key).slot();
    try {
      if (!"none".equals(mutation)) {
        Filter exposed = "physical".equals(mutation) ? frame.planA().physical().filters().get(0)
            : frame.planA().binding().fixedFilters().get(0);
        try {
          replaceFirstCandidate(exposed.value());
        } catch (UnsupportedOperationException expected) {
          // A frozen candidate list may reject the write; a defensive copy may keep it inert.
        }
      }
      assertThat(frame.request().filters()).isEmpty();
      var publication = PreviewCachePublication.fromOutcome(TENANT, "owner", chain.computation.complete(frame));
      assertThat(publication.key()).isEqualTo(key);
      assertThat(coordinator.decideSuccess(slot, publication)).isTrue();
      var consumer = chain.computation.begin(42L, request(), "owner");
      assertThat(consumer.planA().physical().filters().get(0).value()).isEqualTo(List.of("original"));
      var guard = new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
      var result = guard.review(TENANT, "owner", consumer, coordinator.lookup(TENANT, key)).toResponse();
      assertThat(result.rows()).containsExactly(Map.of("name", "original"));
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  @SuppressWarnings("unchecked")
  private static void replaceFirstCandidate(Object value) {
    ((List<Object>) value).set(0, "changed-query");
  }

  private static Resolution freshResolution() {
    var base = resolvedForTest();
    var binding = base.binding();
    RoutingJson json = new RoutingJson(new ObjectMapper());
    BindingForm form = new BindingForm(binding.datasetId(), binding.dataSourceId(), binding.name(),
        binding.namespace(), binding.object(), binding.mapping(),
        List.of(new Filter("p_name", Operator.IN, List.of("original"))), binding.scopeColumns(),
        binding.distribution(), true, binding.version(), null);
    BindingForm persisted = json.read(json.write(form), BindingForm.class);
    BindingView view = new BindingView(binding.id(), binding.datasetId(), binding.dataSourceId(), binding.name(),
        persisted.namespace(), persisted.object(), persisted.mapping(), persisted.fixedFilters(),
        persisted.scopeColumns(), persisted.distribution(), true, binding.version(), null);
    return new Resolution("RESOLVED", base.route(), view, base.candidates(),
        List.copyOf(view.fixedFilters()), base.versions());
  }
}
