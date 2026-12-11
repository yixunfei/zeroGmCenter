package com.gmweb.queryexecution;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot.FieldDecisionPair;
import com.gmweb.service.FieldPolicyService.Decision;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DatasetStreamTest {
  final DatasetQueryPlanner planner = mock(DatasetQueryPlanner.class);
  final DatasetResultMapper mapper = mock(DatasetResultMapper.class);
  final QueryCursor cursor = mock(QueryCursor.class);
  final ConnectorSessions.Lease lease = mock(ConnectorSessions.Lease.class);
  final Runnable permit = mock(Runnable.class);
  final DataConnectionService connections = mock(DataConnectionService.class);
  final DataConnector.Session session = mock(DataConnector.Session.class);
  final ExecutionPermits permits = mock(ExecutionPermits.class);
  final PreviewRequest request = new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 2);
  DatasetStream stream() {
    var stamp = new ExecutionStamp(1, 2, 3, 4, Map.of());
    var summary = new PreviewPlan(1, "Players", "MYSQL", "Route", request.context(), 2, 1000000, 10, 0, "PREVIEW_ONLY", stamp, List.of());
    var binding = new BindingView(3, 1, 4, "Players", "db", "players", List.of(), List.of(), List.of(), null, true, 1, null);
    var plan = new DatasetQueryPlanner.Prepared(new DatasetView(1, 1, "players", "Players", List.of(), 0), null, binding, summary);
    when(planner.prepare(1, request)).thenReturn(plan);
    when(mapper.policySnapshot(plan)).thenReturn(Map.of());
    when(mapper.projectBatch(eq(plan), eq(request), anyList(), anyMap())).thenAnswer(call ->
        new DatasetResultMapper.ProjectedBatch(List.of(new Field("name", ValueType.STRING, true)), call.getArgument(2)));
    return new DatasetStream(new ExecutionPolicyGuard(planner, mapper, plan, request), lease, cursor, () -> {}, permit);
  }

  @Test void validationAfterCursorOpenReturnsPermitOnlyOnce() throws Exception {
    stream();
    when(permits.acquire()).thenReturn(permit);
    when(connections.lease(4)).thenReturn(lease);
    when(lease.session()).thenReturn(session);
    when(session.openCursor(isNull(), any(Runnable.class))).thenReturn(cursor);
    var guard = mock(Runnable.class);
    var refusal = new IllegalStateException("cancelled after open");
    doNothing().doThrow(refusal).when(guard).run();

    var factory = new DatasetStreamFactory(planner, mapper, connections, permits);
    assertThatThrownBy(() -> factory.open(1, request, null, guard)).isSameAs(refusal);
    verify(cursor).close();
    verify(lease).close();
    verify(permit).run();
  }

  @Test void dispatchGuardRefusalKeepsItsReasonAndReturnsPermit() throws Exception {
    stream();
    when(permits.acquire()).thenReturn(permit);
    when(connections.lease(4)).thenReturn(lease);
    when(lease.session()).thenReturn(session);
    when(session.openCursor(isNull(), any(Runnable.class))).thenAnswer(call -> {
      call.<Runnable>getArgument(1).run();
      throw new AssertionError("Cancelled read reached dispatch");
    });
    var guard = mock(Runnable.class);
    var refusal = new IllegalStateException("cancelled before dispatch");
    doNothing().doThrow(refusal).when(guard).run();

    var factory = new DatasetStreamFactory(planner, mapper, connections, permits);
    assertThatThrownBy(() -> factory.open(1, request, null, guard)).isSameAs(refusal);
    verify(lease).close();
    verify(permit).run();
  }
  @Test void lookaheadPreservesEveryRowAndReleasesExactlyOnce() throws Exception {
    var stream = stream(); when(cursor.next()).thenReturn(Map.of("name", "A"), Map.of("name", "B"), Map.of("name", "C"), null);
    assertThat(stream.next(2, 10).rows()).extracting(row -> row.get("name")).containsExactly("A", "B");
    var last = stream.next(2, 10); assertThat(last.rows()).extracting(row -> row.get("name")).containsExactly("C"); assertThat(last.hasMore()).isFalse();
    stream.close(); verify(cursor).close(); verify(lease).close(); verify(permit).run();
  }
  @Test void policyChangesDuringRemoteReadDiscardRawRowsBeforeMapping() throws Exception {
    var stream = stream(); when(cursor.next()).thenAnswer(call -> {
      tightenPolicy();
      return Map.of("name", "secret");
    });
    assertThatThrownBy(() -> stream.next(1, 10)).isInstanceOf(IllegalStateException.class).hasMessageContaining("脱敏");
    verify(mapper, never()).projectBatch(any(), any(), any(), any()); stream.close();
  }
  @Test void scopeChangesDuringRemoteReadDiscardRawRowsBeforeMapping() throws Exception {
    var initial = scopedPlan("north-original");
    var renamed = scopedPlan("north-renamed");
    assertThat(initial.summary().stamp()).isEqualTo(renamed.summary().stamp());
    when(planner.prepare(1, request)).thenReturn(initial);
    when(mapper.policySnapshot(initial)).thenReturn(Map.of());
    when(cursor.next()).thenAnswer(call -> {
      when(planner.prepare(1, request)).thenReturn(renamed);
      return Map.of("name", "old-scope-row");
    }).thenReturn(null);

    var policy = new ExecutionPolicyGuard(planner, mapper, initial, request);
    try (var stream = new DatasetStream(policy, lease, cursor, () -> {}, permit)) {
      assertThatThrownBy(() -> stream.next(1, 10)).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("物理范围");
      assertThat(stream.confirmedComplete()).isFalse();
    }
    verify(mapper, never()).projectBatch(any(), any(), any(), any());
    verify(cursor).close();
    verify(lease).close();
    verify(permit).run();
  }

  private DatasetQueryPlanner.Prepared scopedPlan(String name) {
    var stamp = new ExecutionStamp(1, 2, 3, 4, Map.of("binding", 1L));
    var summary = new PreviewPlan(1, "Players", "MYSQL", "Route", request.context(), 2, 1_000_000,
        10, 1, "PREVIEW_ONLY", stamp, List.of());
    var binding = new BindingView(3, 1, 4, "Players", "db", "players", List.of(), List.of(),
        List.of(new ScopeColumn(ScopeValue.ZONE_NAME, "zone_name")), Distribution.SHARED_OBJECT, true, 1, null);
    var physical = new ReadRequest("db", "players", request.fields(),
        List.of(new Filter("zone_name", Operator.EQ, name)), List.of(), 2);
    return new DatasetQueryPlanner.Prepared(new DatasetView(1, 1, "players", "Players", List.of(), 0),
        physical, binding, summary);
  }

  @Test void budgetOverflowCannotMasqueradeAsSuccessfulCompleteBatch() throws Exception {
    var stream = stream(); when(cursor.next()).thenReturn(Map.of("name", "A"));
    assertThatThrownBy(() -> stream.next(2, 2)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("预算"); stream.close();
  }
  @Test void pageBasedCursorAtExactBudgetFailsWithoutProbingForAPendingRow() throws Exception {
    var stream = stream(); when(cursor.next()).thenReturn(Map.of("name", "A"), Map.of("name", "B"));
    when(cursor.probeNeedsNewPageRequest()).thenReturn(true); // page drained, end unconfirmed
    assertThatThrownBy(() -> stream.next(2, 2)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("预算");
    verify(cursor, times(2)).next(); // no third read whose only purpose is the hasMore lookahead
    stream.close();
  }
  @Test void dataEndingExactlyAtTheBudgetReturnsACompleteFinalBatch() throws Exception {
    var stream = stream(); when(cursor.next()).thenReturn(Map.of("name", "A"), Map.of("name", "B"), null);
    var last = stream.next(2, 2); // end confirmable locally: no page request, no data loss
    assertThat(last.rows()).extracting(row -> row.get("name")).containsExactly("A", "B");
    assertThat(last.hasMore()).isFalse(); stream.close();
    verify(cursor).close(); verify(lease).close(); verify(permit).run();
  }
  @Test void driverDetailsNeverEscapeRemoteReadErrors() throws Exception {
    var stream = stream(); when(cursor.next()).thenThrow(new IllegalStateException("password=private-endpoint"));
    assertThatThrownBy(() -> stream.next(1, 10)).isInstanceOf(ConnectionFailure.class).hasMessageNotContaining("private-endpoint"); stream.close();
  }
  @Test void terminalBatchCarriesTheCursorCompletenessProof() throws Exception {
    var stream = stream(); when(cursor.next()).thenReturn(Map.of("name", "A"), Map.of("name", "B"), null);
    when(cursor.confirmsCompleteRead()).thenReturn(true); // explicit end marker, like HTTP hasNext=false
    assertThat(stream.next(2, 10).hasMore()).isFalse();
    assertThat(stream.confirmedComplete()).isTrue(); stream.close();
  }
  @Test void policyChangesWhileClosingTheTerminalCursorWithholdTheBatchAndCompleteness() throws Exception {
    var stream = stream();
    when(cursor.next()).thenReturn(Map.of("name", "sample")).thenReturn(null);
    when(cursor.confirmsCompleteRead()).thenReturn(true);
    doAnswer(call -> {
      tightenPolicy();
      return null;
    }).when(cursor).close();

    assertThatThrownBy(() -> stream.next(2, 10))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("脱敏");
    assertThat(stream.confirmedComplete()).isFalse();
    stream.close();
    verify(cursor).close();
    verify(lease).close();
    verify(permit).run();
  }

  private void tightenPolicy() {
    var denied = new Decision(false, false, null, "revoked");
    when(mapper.policySnapshot(any())).thenReturn(Map.of("name", new FieldDecisionPair(denied, denied)));
  }
  @Test void unconfirmedCursorEndNeverCountsAsACompleteRead() throws Exception {
    var stream = stream(); when(cursor.next()).thenReturn(Map.of("name", "A"), Map.of("name", "B"), null);
    when(cursor.confirmsCompleteRead()).thenReturn(false); // closed early / aborted without end marker
    assertThat(stream.next(2, 10).hasMore()).isFalse();
    assertThat(stream.confirmedComplete()).isFalse(); // a publisher must refuse success here
    stream.close();
  }
  @Test void failedOrCancelledReadsNeverReportComplete() throws Exception {
    var stream = stream(); when(cursor.next()).thenThrow(new IllegalStateException("查询已取消"));
    assertThatThrownBy(() -> stream.next(1, 10)).isInstanceOf(IllegalStateException.class);
    assertThat(stream.confirmedComplete()).isFalse(); stream.close();
  }
}
