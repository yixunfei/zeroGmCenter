package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.FieldPolicyService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DatasetQueryRevocationTest {
  private final DatasetAuthorization authorization = mock(DatasetAuthorization.class);
  private final DatasetRoutingService routing = mock(DatasetRoutingService.class);
  private final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
  private final DatasetCatalogService.ScopedDataset scoped = new DatasetCatalogService.ScopedDataset(
      new Dataset(), new RoutingContextService.Resolved(Map.of(), Map.of()));
  private final DataAccessService access = mock(DataAccessService.class);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final DatasetFieldAccess fieldAccess = new DatasetFieldAccess(policies);
  private final ConnectorCatalog connectors = new ConnectorCatalog(List.of(new com.gmweb.datasource.jdbc.JdbcConnector(ConnectorType.MYSQL)));
  private final DatasetQueryPlanner planner = new DatasetQueryPlanner(authorization, catalog, routing, fieldAccess, connectors);
  private final Context context = new Context(null, null, null, null);
  private final DatasetView datasetView = new DatasetView(1, 1, "players", "Players",
      List.of(new Field("name", ValueType.STRING, false)), 0);
  private final PreviewRequest request = new PreviewRequest(context, List.of("name"),
      List.of(new Filter("name", Operator.EQ, "Ada")), List.of(), 20);
  private final DatasetDrilldownReceipt receipts = new DatasetDrilldownReceipt(new ObjectMapper().findAndRegisterModules(),
      "test-key-for-signed-relative-time-receipts");
  private final DatasetQueryService service = new DatasetQueryService(planner, access, policies, fieldAccess, Optional.empty(), receipts);

  @BeforeEach void arrangeExternalRead() {
    List<Field> fields = List.of(new Field("name", ValueType.STRING, false));
    when(authorization.requireForPlan(1, context)).thenReturn(scoped);
    when(catalog.view(scoped.dataset())).thenReturn(datasetView);
    BindingView binding = new BindingView(1, 1, 2, "Players", "game", "players",
        List.of(new FieldMapping("name", "name")), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
    var route = new RouteView(1, 1, 1, "Default", new ScopePolicy(Map.of()), 100, true, 0);
    when(routing.resolveForPlan(scoped))
        .thenReturn(planned(new Resolution("RESOLVED", route, binding, List.of(), List.of(), Map.of())));
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new FieldPolicyService.Decision(true, false, null, null));
    when(policies.decideViews("dataset:1", Set.of("name")))
        .thenReturn(Map.of("name", new FieldPolicyService.Decision(true, false, null, null)));
    when(access.read(eq(2L), any(), eq("reader"))).thenReturn(new ReadResult(fields, List.of(Map.of("name", "Ada")), false, "COMPLETE", 1));
  }

  @AfterEach void clearTenant() { TenantContext.clear(); }

  @Test void relativeDrilldownUsesTheOriginalReferenceForFlatAndGroupedConditions() {
    PreviewRequest original = relativeReport();
    TenantContext.set(1L);
    var reference = Instant.parse("2026-03-09T03:59:59.321Z");
    var preview = planner.prepare(1, original, reference);
    String token = receipts.issue(reference, original, preview, "reader");

    var result = service.drilldown(1, original, preview.summary().stamp(), Map.of("name", "Ada"), token, "reader");

    assertThat(result.rows()).containsExactly(Map.of("name", "Ada"));
    assertThat(result.receipt().drilldown()).isFalse();
    var sent = ArgumentCaptor.forClass(ReadRequest.class);
    verify(access).read(eq(2L), sent.capture(), eq("reader"));
    var detail = sent.getValue();
    assertThat(detail.aggregation()).isNull();
    assertThat(detail.filters().get(0).requireTimeBounds()).isEqualTo(new RelativeTime.Bounds(
        Instant.parse("2026-03-09T02:59:59.321Z"), reference));
    assertThat(detail.filters().get(1)).isEqualTo(new Filter("name", Operator.EQ, "Ada"));
    assertThat(detail.filterGroup().leaves().get(0).requireTimeBounds()).isEqualTo(new RelativeTime.Bounds(
        Instant.parse("2026-03-08T05:00:00Z"), Instant.parse("2026-03-09T04:00:00Z")));
  }

  @Test void refusesMissingAlteredOrReplayedRelativeResultBeforeSourceRead() {
    PreviewRequest original = relativeReport();
    TenantContext.set(1L);
    var response = service.read(1, original, "reader");
    assertThat(response.receipt().drilldown()).isTrue();
    String token = response.receipt().drilldownToken();
    assertThat(token).isNotBlank();
    var group = Map.<String, Object>of("name", "Ada");
    clearInvocations(access);

    assertThatThrownBy(() -> service.drilldown(1, original, null, group, null, "reader"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("重新运行查询");
    assertThatThrownBy(() -> service.drilldown(1, original, null, group, "1" + token, "reader"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("重新运行查询");
    assertThatThrownBy(() -> service.drilldown(1, original, null, group, token, "other"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("重新运行查询");
    var changed = new PreviewRequest(context, original.fields(), original.filters(), List.of(), 19,
        original.aggregation(), original.filterGroup());
    assertThatThrownBy(() -> service.drilldown(1, changed, null, group, token, "reader"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("重新运行查询");
    TenantContext.set(2L);
    assertThatThrownBy(() -> service.drilldown(1, original, null, group, token, "reader"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("重新运行查询");
    verifyNoInteractions(access);
  }

  @Test void withholdsDrilldownWhenAnAggregateOnlyFieldLosesViewAccessDuringTheRead() {
    var base = relativeReport();
    var aggregation = new Aggregation(List.of("name"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_NON_NULL, "createdAt")));
    var original = new PreviewRequest(context, base.fields(), base.filters(), List.of(), 20, aggregation, base.filterGroup());
    TenantContext.set(1L);
    var reference = Instant.parse("2026-03-09T03:59:59.321Z");
    var plan = planner.prepare(1, original, reference);
    String token = receipts.issue(reference, original, plan, "reader");
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(invocation -> {
      when(policies.decide("dataset:1", "createdAt", FieldPolicyService.Action.VIEW))
          .thenReturn(new FieldPolicyService.Decision(false, false, null, "revoked"));
      return new ReadResult(datasetView.fields(), List.of(Map.of("name", "Ada")), false, "COMPLETE", 1);
    });

    assertThatThrownBy(() -> service.drilldown(1, original, null, Map.of("name", "Ada"), token, "reader"))
        .isInstanceOf(AccessDeniedException.class);
    verify(access).read(eq(2L), any(), eq("reader"));
  }

  private PreviewRequest relativeReport() {
    var fields = List.of(datasetView.fields().get(0), new Field("createdAt", ValueType.DATETIME, false));
    when(catalog.view(scoped.dataset())).thenReturn(new DatasetView(1, 1, "players", "Players", fields, 0));
    var current = routing.resolveForPlan(scoped).resolution();
    var binding = new BindingView(1, 1, 2, "Players", "game", "players",
        List.of(new FieldMapping("name", "name"), new FieldMapping("createdAt", "created_at")),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
    when(routing.resolveForPlan(scoped)).thenReturn(planned(new Resolution("RESOLVED", current.route(), binding,
        List.of(), List.of(), Map.of())));
    var rolling = new RelativeTime(RelativeTime.Mode.ROLLING, TimeBucket.Unit.HOUR, 1, null);
    var calendar = new RelativeTime(RelativeTime.Mode.CURRENT_CALENDAR, TimeBucket.Unit.DAY, 1, "America/New_York");
    var nested = new ConditionGroup(ConditionGroup.Logic.AND, List.of(relativeFilter(calendar)), List.of());
    var aggregation = new Aggregation(List.of("name"), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
    return new PreviewRequest(context, request.fields(), List.of(relativeFilter(rolling)), List.of(), 20, aggregation, nested);
  }

  private static Filter relativeFilter(RelativeTime rule) {
    return new Filter("createdAt", Operator.IN_RELATIVE_TIME, null, Filter.Requirement.ANY, rule, null);
  }

  private static DatasetRoutingService.PlannedRoute planned(Resolution resolution) {
    return new DatasetRoutingService.PlannedRoute(resolution, ConnectorType.MYSQL, 10);
  }

  @Test void revokedGrantCannotReleaseAnInFlightResult() {
    when(authorization.requireForPlan(1, context)).thenReturn(scoped).thenThrow(new AccessDeniedException("revoked"));
    assertThatThrownBy(() -> service.read(1, request, "reader")).isInstanceOf(AccessDeniedException.class);
    verify(access).read(eq(2L), any(), eq("reader"));
    verify(policies, never()).maskRow(anyString(), anyMap());
  }

  @Test void revokedSearchPermissionCannotReleaseMatchingRows() {
    when(policies.decide("dataset:1", "name", FieldPolicyService.Action.SEARCH))
        .thenReturn(new FieldPolicyService.Decision(true, false, null, null))
        .thenReturn(new FieldPolicyService.Decision(false, false, null, "revoked"));
    assertThatThrownBy(() -> service.read(1, request, "reader")).isInstanceOf(AccessDeniedException.class);
    verify(access).read(eq(2L), any(), eq("reader"));
    verify(policies, never()).maskRow(anyString(), anyMap());
  }

  @Test void deferredReadReportsTheSameViewDecisionUsedForItsColumnsAndRows() {
    var allowed = new FieldPolicyService.Decision(true, false, null, null);
    var masked = new FieldPolicyService.Decision(true, true, "FULL", "Policy PII");
    var revoked = new FieldPolicyService.Decision(false, false, null, "revoked");
    when(policies.decide("dataset:1", "name", FieldPolicyService.Action.VIEW))
        .thenReturn(allowed, allowed, revoked);
    when(policies.decideViews("dataset:1", Set.of("name")))
        .thenReturn(Map.of("name", masked), Map.of("name", revoked));
    when(policies.mask("Ada", "FULL")).thenReturn("[REDACTED]");

    var pending = service.readPinnedForDelivery(1, request, null, "reader");
    assertThat(pending.projection()).containsEntry("name", masked);
    assertThat(pending.result().fields()).extracting(Field::name).containsExactly("name");
    assertThat(pending.result().rows()).containsExactly(Map.of("name", "[REDACTED]"));
    verify(policies, times(2)).decide("dataset:1", "name", FieldPolicyService.Action.VIEW);
    verify(policies).decideViews("dataset:1", Set.of("name"));
  }

  @Test void batchProjectionWithholdsAFieldRevokedAtDelivery() {
    var selected = new PreviewRequest(context, List.of("name", "email"), List.of(), List.of(), 20);
    var logicalFields = List.of(new Field("name", ValueType.STRING, false), new Field("email", ValueType.STRING, false));
    when(catalog.view(scoped.dataset())).thenReturn(new DatasetView(1, 1, "players", "Players", logicalFields, 0));
    Resolution initial = routing.resolveForPlan(scoped).resolution();
    var binding = new BindingView(1, 1, 2, "Players", "game", "players",
        List.of(new FieldMapping("name", "name"), new FieldMapping("email", "email")),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
    when(routing.resolveForPlan(scoped)).thenReturn(planned(new Resolution("RESOLVED", initial.route(), binding,
        initial.candidates(), initial.enforcedFilters(), initial.versions())));
    when(access.read(eq(2L), any(), eq("reader"))).thenReturn(new ReadResult(logicalFields,
        List.of(Map.of("name", "Ada", "email", "private@example.com")), false, "COMPLETE", 1));
    var allowed = new FieldPolicyService.Decision(true, false, null, null);
    var revoked = new FieldPolicyService.Decision(false, false, null, "revoked");
    when(policies.decideViews("dataset:1", Set.of("name", "email")))
        .thenReturn(Map.of("name", allowed, "email", revoked));

    var delivered = service.readPinnedForDelivery(1, selected, null, "reader");

    assertThat(delivered.projection()).containsEntry("email", revoked);
    assertThat(delivered.result().fields()).extracting(Field::name).containsExactly("name");
    assertThat(delivered.result().rows()).containsExactly(Map.of("name", "Ada"));
    var order = inOrder(access, policies);
    order.verify(access).read(eq(2L), any(), eq("reader"));
    order.verify(policies).decideViews("dataset:1", Set.of("name", "email"));
  }

  @Test void pinnedConfigurationDriftStopsBeforeAnyExternalRead() {
    var stale = new ExecutionStamp(1, 1, 1, 2, Map.of("connection", 99L));
    assertThatThrownBy(() -> service.readPinned(1, request, stale, "reader")).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(access);
  }

  @Test void changedRouteDuringExternalReadCannotReleaseRows() {
    Resolution initial = routing.resolveForPlan(scoped).resolution();
    Resolution changed = new Resolution(initial.status(), initial.route(), initial.binding(), List.of(), List.of(), Map.of("route", 1L));
    when(routing.resolveForPlan(scoped)).thenReturn(planned(initial), planned(changed));
    assertThatThrownBy(() -> service.read(1, request, "reader")).isInstanceOf(IllegalStateException.class);
    verify(access).read(eq(2L), any(), eq("reader"));
    verify(policies, never()).maskRow(anyString(), anyMap());
  }

  @Test void changedResolvedScopeWithTheSameVersionsCannotReleaseRows() {
    var oldScope = resolvedZone("north-original");
    var newScope = resolvedZone("north-renamed");
    when(routing.resolveForPlan(scoped)).thenReturn(planned(oldScope));
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(call -> {
      ReadRequest dispatched = call.getArgument(1);
      assertThat(dispatched.filters()).contains(new Filter("zone_name", Operator.EQ, "north-original"));
      when(routing.resolveForPlan(scoped)).thenReturn(planned(newScope));
      return new ReadResult(datasetView.fields(), List.of(Map.of("name", "Ada")), false, "COMPLETE", 1);
    });

    assertThat(oldScope.versions()).isEqualTo(newScope.versions());
    assertThatThrownBy(() -> service.readPinnedForDelivery(1, request, null, "reader"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("物理范围");
    verify(access).read(eq(2L), any(), eq("reader"));
  }

  private Resolution resolvedZone(String name) {
    Resolution base = routing.resolveForPlan(scoped).resolution();
    BindingView binding = base.binding();
    var fixed = new Filter("enabled", Operator.EQ, true);
    var scoped = new BindingView(binding.id(), binding.datasetId(), binding.dataSourceId(), binding.name(),
        binding.namespace(), binding.object(), binding.mapping(), List.of(fixed),
        List.of(new ScopeColumn(ScopeValue.ZONE_NAME, "zone_name")), Distribution.SHARED_OBJECT,
        binding.enabled(), binding.version(), null);
    return new Resolution(base.status(), base.route(), scoped, base.candidates(),
        List.of(fixed, new Filter("zone_name", Operator.EQ, name)), base.versions());
  }

  @Test void planRejectsCombinedPredicateBudgetBeforeExecution() {
    Resolution initial = routing.resolveForPlan(scoped).resolution();
    List<Filter> enforced = java.util.Collections.nCopies(30, new Filter("name", Operator.NE, "hidden"));
    when(routing.resolveForPlan(scoped))
        .thenReturn(planned(new Resolution(initial.status(), initial.route(), initial.binding(), List.of(), enforced, Map.of())));
    assertThatThrownBy(() -> planner.prepare(1, request)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("30");
    verifyNoInteractions(access);
  }
}
