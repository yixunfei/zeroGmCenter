package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.dataset;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingJson;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.ControlledChain;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Review counterexamples: no production rollback, real planner/AEF/key/guard/coordinator. */
class PreviewCachePublicationReviewV01Test {
  @Test
  void exposedPhysicalPredicatesMustNotChangeTheQueryPublishedUnderTheFrozenKey() {
    ControlledChain chain = new ControlledChain();
    when(chain.access.read(anyLong(), any(), anyString())).thenAnswer(call -> {
      var physical = (com.gmweb.datasource.DataContract.ReadRequest) call.getArgument(1);
      String selected = physical.filters().isEmpty() ? "original" : "changed-query";
      return new ReadResult(List.of(), List.of(Map.of("p_name", selected)), false, "COMPLETE", 0L);
    });
    var frame = chain.computation.begin(42L, request(), "owner");
    var originalKey = frameKey(frame);
    var coordinator = new PreviewCacheCoordinator(PreviewCacheCoordinator.Settings.defaults(), () -> 1000L);
    var slot = coordinator.registerOrJoin(TENANT, originalKey).slot();
    try {
      // Public plan getter exposes the planner's mutable ArrayList. A safe read-only view
      // may reject this write; a defensive getter copy may accept it without changing D.
      try {
        frame.planA().physical().filters().add(new Filter("p_name", Operator.EQ, "changed-query"));
      } catch (UnsupportedOperationException expected) {
        // Continue through the same real chain to prove the original computation remains valid.
      }
      assertThat(frame.request().filters()).isEmpty();
      var publication = PreviewCachePublication.fromOutcome(TENANT, "owner", chain.computation.complete(frame));
      assertThat(publication.key()).isEqualTo(originalKey);
      assertThat(coordinator.decideSuccess(slot, publication)).isTrue();
      var consumer = chain.computation.begin(42L, request(), "owner");
      var guard = new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
      var response = guard.review(TENANT, "owner", consumer, coordinator.lookup(TENANT, originalKey)).toResponse();
      assertThat(response.rows()).containsExactly(Map.of("name", "original"));
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  @Test
  void schemaSourceMutationAfterCompletionMustNotRebindAnOldPayloadToANewKey() {
    ControlledChain chain = new ControlledChain();
    // Same mutable list shape produced by DatasetCatalogService.view -> RoutingJson.fields.
    RoutingJson json = new RoutingJson(new ObjectMapper());
    List<Field> metadata = json.fields(json.write(dataset().fields()));
    DatasetView view = new DatasetView(42, 1, "players", "Players", metadata, 3);
    when(chain.catalog.view(chain.domain)).thenReturn(view);
    chain.sourceRows("owner", List.of(Map.of("p_name", "original")));
    var frame = chain.computation.begin(42L, request(), "owner");
    var originalKey = frameKey(frame);
    var outcome = chain.computation.complete(frame);
    assertThat(outcome.classification().payload().fields().get(0).type()).isEqualTo(ValueType.STRING);
    metadata.set(0, new Field("name", ValueType.INTEGER, null, true)); // after F, before publication
    var publication = PreviewCachePublication.fromOutcome(TENANT, "owner", outcome);
    assertThat(publication.key()).as("completed payload must keep its original schema evidence").isEqualTo(originalKey);
  }

  @Test
  void untouchedFrameAndFreshConsumerRemainAValidControl() {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows("owner", List.of(Map.of("p_name", "original")));
    var publication = chain.publish(TENANT, "owner");
    var consumer = chain.computation.begin(42L, request(), "owner");
    var guard = new PreviewCacheReuseGuard(chain.planner, chain.fieldAccess, chain.policies);
    assertThat(guard.review(TENANT, "owner", consumer, publication).toResponse().rows())
        .containsExactly(Map.of("name", "original"));
  }

  private static PreviewCacheKey frameKey(PreviewCacheComputation.RequestFrame frame) {
    return PreviewCacheKey.canonical(TENANT, "owner", frame.planA().summary().stamp(),
        frame.request(), frame.planA().dataset(), frame.snapshotA());
  }
}
