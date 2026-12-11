package com.gmweb.routing;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.service.FieldPolicyService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AggregateFieldPolicyTest {
  @Test void masksCannotBeBypassedByGroupingOrDistinctCount() {
    var policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new FieldPolicyService.Decision(true, false, null, null));
    when(policies.decide("dataset:1", "email", FieldPolicyService.Action.VIEW)).thenReturn(new FieldPolicyService.Decision(true, true, "EMAIL", "PII"));
    var fields = new DatasetFieldAccess(policies);
    for (var aggregation : List.of(new Aggregation(List.of("email"), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null))),
        new Aggregation(List.of(), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_DISTINCT, "email"))))) {
      var request = new PreviewRequest(new Context(null, null, null, null), List.of("email"), List.of(), List.of(), 20, aggregation);
      assertThatThrownBy(() -> fields.require(1, request)).isInstanceOf(AccessDeniedException.class);
    }
  }
  @Test void batchMappingChecksPolicyOncePerFieldAndMasksEveryRow() {
    var policies = mock(FieldPolicyService.class); var access = new DatasetFieldAccess(policies);
    when(policies.decideViews("dataset:1", Set.of("email")))
        .thenReturn(Map.of("email", new FieldPolicyService.Decision(true, true, "FULL", "PII")));
    when(policies.mask(anyString(), eq("FULL"))).thenReturn("[REDACTED]");
    var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
    var binding = new BindingView(1, 1, 1, "Source", "game", "players", List.of(new FieldMapping("email", "address")), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
    var plan = new DatasetQueryPlanner.Prepared(dataset, null, binding, null);
    var request = new PreviewRequest(new Context(null, null, null, null), List.of("email"), List.of(), List.of(), 20);
    var rows = new DatasetResultMapper(policies, access).rows(plan, request, Collections.nCopies(200, Map.of("address", "secret@example.com")));
    assertThat(rows).allSatisfy(row -> assertThat(row).containsEntry("email", "[REDACTED]"));
    verify(policies).decideViews("dataset:1", Set.of("email"));
  }

  @Test void aggregationColumnsUseStableMetricAliasNotLocalizedLabel() {
    var policies = mock(FieldPolicyService.class); var access = new DatasetFieldAccess(policies);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new FieldPolicyService.Decision(true, false, null, null));
    var dataset = new DatasetView(1, 1, "players", "Players",
        List.of(new com.gmweb.datasource.DataContract.Field("server_id", ValueType.STRING, true),
            new com.gmweb.datasource.DataContract.Field("balance", ValueType.DECIMAL, true)), 0);
    var binding = new BindingView(1, 1, 1, "Source", "game", "players",
        List.of(new FieldMapping("server_id", "server_id"), new FieldMapping("balance", "balance")), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
    var plan = new DatasetQueryPlanner.Prepared(dataset, null, binding, null);
    var aggregation = new Aggregation(List.of("server_id"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null), new Aggregation.Metric(Aggregation.Operation.SUM, "balance")));
    var request = new PreviewRequest(new Context(null, null, null, null), List.of("server_id", "balance"), List.of(), List.of(), 20, aggregation);
    var mapper = new DatasetResultMapper(policies, access);
    // field names must keep the machine contract __gm_metric_N (frontend aggregation detection
    // and persisted visualization configs depend on it); friendly labels are rendered in the UI.
    assertThat(mapper.columns(plan, request))
        .extracting(com.gmweb.datasource.DataContract.Field::name)
        .containsExactly("server_id", "__gm_metric_0", "__gm_metric_1");
    var rows = mapper.rows(plan, request, List.of(Map.of("server_id", "p2", "__gm_metric_0", 425, "__gm_metric_1", 22631.25)));
    assertThat(rows).singleElement().satisfies(row -> {
      assertThat(row).containsEntry("__gm_metric_0", 425);
      assertThat(row).containsEntry("__gm_metric_1", 22631.25);
      assertThat(row).containsEntry("server_id", "p2");
    });
  }
}
