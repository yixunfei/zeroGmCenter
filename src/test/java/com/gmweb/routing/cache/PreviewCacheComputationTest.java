package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.jdbc.JdbcConnector;
import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetAuthorization;
import com.gmweb.routing.DatasetCatalogService;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.DatasetRoutingService;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.ScopePolicy;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.access.AccessDeniedException;

/**
 * H07-PREVIEW-CACHE-AEF R1: the single-source computation against the real planner (controlled
 * downstream), the real mapper, the real snapshot and the real codec. Policy state is controlled
 * content state on a spy so the real {@link FieldPolicyService#mask} still runs; the source read
 * is the only mocked external boundary. Failures are proven by real downstream state changes,
 * never by "guard N throws" sequencing alone.
 */
class PreviewCacheComputationTest {
  private static final Context CONTEXT = new Context(1L, null, null, null);
  private static final Decision BASE = new Decision(true, false, null, null);
  /** S1: secret masked (FULL); everything else plain; filter-only field note searchable. */
  private static final Map<String, Decision> S1_VIEWS = Map.of("secret", new Decision(true, true, "FULL", "PII"));
  private static final BigDecimal BIG = new BigDecimal("12345678901234567890.123456789");
  private static final DatasetView DATASET = new DatasetView(7, 1, "players", "Players",
      List.of(new Field("name", ValueType.STRING, true), new Field("secret", ValueType.STRING, true),
          new Field("note", ValueType.STRING, true), new Field("amount", ValueType.DECIMAL, true),
          new Field("nick", ValueType.STRING, true)), 1);
  private static final BindingView BINDING = new BindingView(1, 7, 2, "Source", "game", "players",
      List.of(new FieldMapping("name", "p_name"), new FieldMapping("secret", "p_secret"),
          new FieldMapping("note", "p_note"), new FieldMapping("amount", "p_amount"),
          new FieldMapping("nick", "p_nick")), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
  private static final RouteView ROUTE = new RouteView(1, 7, 1, "Default", new ScopePolicy(Map.of()), 100, true, 0);
  private static final Resolution RESOLVED =
      new Resolution("RESOLVED", ROUTE, BINDING, List.of(), List.of(), Map.of());
  private static final PreviewRequest REQUEST = new PreviewRequest(CONTEXT,
      List.of("name", "secret", "amount", "nick"), List.of(new Filter("note", Operator.EQ, "x")), List.of(), 10);

  private final DatasetAuthorization authorization = mock(DatasetAuthorization.class);
  private final DatasetRoutingService routing = mock(DatasetRoutingService.class);
  private final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
  private final DatasetCatalogService.ScopedDataset scoped = new DatasetCatalogService.ScopedDataset(
      new Dataset(), new RoutingContextService.Resolved(Map.of(), Map.of()));
  private final DataAccessService access = mock(DataAccessService.class);
  private final FieldPolicyService policies = spy(new FieldPolicyService(null, null, null, event -> {}));
  private final DatasetFieldAccess fieldAccess = new DatasetFieldAccess(policies);
  private final ConnectorCatalog connectors =
      new ConnectorCatalog(List.of(new JdbcConnector(ConnectorType.MYSQL)));
  private final DatasetQueryPlanner planner =
      new DatasetQueryPlanner(authorization, catalog, routing, fieldAccess, connectors);
  private final DatasetResultMapper mapper = new DatasetResultMapper(policies, fieldAccess);
  private final PreviewCacheComputation computation =
      new PreviewCacheComputation(planner, access, mapper, fieldAccess, policies);

  @BeforeEach void arrangeRoutingAndSource() {
    when(authorization.requireForPlan(7, CONTEXT)).thenReturn(scoped);
    when(catalog.view(scoped.dataset())).thenReturn(DATASET);
    when(routing.resolveForPlan(scoped))
        .thenReturn(new DatasetRoutingService.PlannedRoute(RESOLVED, ConnectorType.MYSQL, 10));
    stubDecisions(S1_VIEWS, Map.of());
    when(access.read(eq(2L), any(), eq("reader"))).thenReturn(sourceResult(sourceRow("ann", null)));
  }

  private void stubDecisions(Map<String, Decision> views, Map<String, Decision> searches) {
    doAnswer(call -> {
      String field = call.getArgument(1);
      return call.getArgument(2) == Action.VIEW ? views.getOrDefault(field, BASE) : searches.getOrDefault(field, BASE);
    }).when(policies).decide(anyString(), anyString(), any());
  }

  private static Map<String, Object> sourceRow(String name, Object nick) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("p_name", name);
    row.put("p_secret", "s3cr3t");
    row.put("p_amount", BIG);
    row.put("p_note", "x");
    row.put("p_nick", nick);
    return row;
  }

  private static ReadResult sourceResult(Map<String, Object> row) {
    return new ReadResult(List.of(), List.of(row), false, "COMPLETE", 0);
  }

  // Group 1: no change end to end — A/E/F captures, prepare before the read and after the
  // mapping, exactly one source read, real mask, five components, legal 0ms, O1 evidence.
  @Test void unchangedPolicyAndStampProduceMaskedFrozenResultWithExactlyOneRead() {
    var frame = computation.begin(7, REQUEST, "reader");
    assertThat(frame.datasetId()).isEqualTo(7);
    assertThat(frame.actor()).isEqualTo("reader");
    assertThat(frame.planA()).isNotNull();
    assertThat(frame.snapshotA()).isNotNull();
    verify(access, never()).read(anyLong(), any(), anyString()); // begin performs no source read

    var outcome = computation.complete(frame);
    InOrder order = inOrder(routing, access);
    order.verify(routing).resolveForPlan(scoped); // A: first prepare
    order.verify(access).read(eq(2L), same(frame.planA().physical()), eq("reader")); // D: once, the frame's plan
    order.verify(routing).resolveForPlan(scoped); // F: genuinely new prepare after the mapping
    verify(routing, times(2)).resolveForPlan(scoped);
    verifyNoMoreInteractions(access);

    assertThat(outcome.response().truncated()).isFalse();
    assertThat(outcome.response().completeness()).isEqualTo("COMPLETE");
    assertThat(outcome.response().elapsedMs()).isZero(); // legal 0 is never recomputed
    assertThat(outcome.response().fields()).extracting(Field::name)
        .containsExactly("name", "secret", "amount", "nick");
    assertThat(outcome.response().rows()).singleElement().satisfies(row -> assertThat(row)
        .containsExactly(entry("name", "ann"), entry("secret", "[REDACTED]"),
            entry("amount", BIG), entry("nick", (Object) null)));
    assertThat(outcome.response().rows().get(0).get("amount")).isSameAs(BIG); // precision untouched
    verify(policies).mask("s3cr3t", "FULL"); // the real mask ran per S1

    assertThat(outcome.classification().kind()).isEqualTo(PreviewCacheValueCodec.OutcomeKind.STOREABLE);
    assertThat(outcome.classification().storageEligible()).isTrue();
    var payload = outcome.classification().payload();
    assertThat(payload.rows()).isEqualTo(outcome.response().rows()); // same content
    assertThat(payload.toResponse()).isNotSameAs(outcome.response()); // but distinguishable containers
    assertThat(outcome.stamp()).isEqualTo(frame.planA().summary().stamp());
    assertThat(frame.snapshotA().sameAs(outcome.policySnapshot())).isTrue();
    assertThat(frame.snapshotA().byField()).containsKeys("name", "secret", "amount", "nick", "note");
  }

  // Group 2: policy flips S1→S2 between D and E; the SEARCH-only change of the filter-only
  // field never alters VIEW output, only the E comparison catches it.
  @Test void searchOnlyPolicyChangeAfterTheReadFailsBeforeMappingWithoutFFreezeOrResult() {
    var frame = computation.begin(7, REQUEST, "reader");
    stubDecisions(S1_VIEWS, Map.of("note", new Decision(false, false, null, "revoked")));
    clearInvocations(policies);
    assertThatThrownBy(() -> computation.complete(frame))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("预览期间字段策略发生变化，已放弃本次结果");
    verify(access, times(1)).read(eq(2L), any(), eq("reader")); // D happened once
    verify(routing, times(1)).resolveForPlan(scoped); // F prepare never ran
    verify(policies, never()).mask(any(), any()); // the real mapper never consumed anything
  }

  // Group 3: the change lands after the mapping really completed and before F observes it; the
  // spy delegates to the real mapper first, then flips the controlled policy content.
  @Test void policyChangeAfterRealMappingIsRejectedByTheFCaptureOnly() {
    DatasetResultMapper spyMapper = spy(mapper);
    var withSpy = new PreviewCacheComputation(planner, access, spyMapper, fieldAccess, policies);
    var frame = withSpy.begin(7, REQUEST, "reader");
    var mapped = new AtomicReference<ReadResult>();
    var consumed = new AtomicReference<PreviewCachePolicySnapshot>();
    doAnswer(call -> {
      ReadResult result = (ReadResult) call.callRealMethod(); // real map consumes the passed S_E
      mapped.set(result);
      consumed.set(call.getArgument(3));
      // S2 keeps every gate green (allowed) but changes the captured decision content.
      stubDecisions(Map.of("secret", new Decision(true, true, "ACCOUNT", "rotation")), Map.of());
      return result;
    }).when(spyMapper).map(any(), any(), any(), any());

    assertThatThrownBy(() -> withSpy.complete(frame))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("查询完成后字段策略发生变化，已放弃本次结果");
    assertThat(mapped.get()).isNotNull(); // the mapped result really existed
    assertThat(mapped.get().rows()).hasSize(1);
    assertThat(consumed.get()).isNotSameAs(frame.snapshotA()); // a fresh E capture
    assertThat(frame.snapshotA().sameAs(consumed.get())).isTrue(); // content-equal to S1
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(spyMapper, times(1)).map(any(), any(), any(), any());
  }

  // Group 4a: transient S2 during D that recovers to S1 before E is a legal success (ABA on
  // committed values only); the flip happens inside the source-read boundary.
  @Test void transientPolicyFlipInsideTheSourceReadRecoversBeforeEAndSucceeds() {
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(call -> {
      stubDecisions(Map.of("secret", new Decision(false, false, null, "revoked")), Map.of()); // S2 mid-read
      stubDecisions(S1_VIEWS, Map.of()); // back to S1 before returning
      return sourceResult(sourceRow("ann", null));
    });
    var frame = computation.begin(7, REQUEST, "reader");
    var outcome = computation.complete(frame);
    assertThat(outcome.response().rows()).singleElement()
        .satisfies(row -> assertThat(row.get("secret")).isEqualTo("[REDACTED]")); // masked per S1
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(routing, times(2)).resolveForPlan(scoped);
  }

  // Group 4b: a different but fully consistent policy state succeeds end to end and shows the
  // real masking difference (secret plain under this state).
  @Test void differentButConsistentPolicyStateSucceedsWithRealMaskingDifference() {
    stubDecisions(Map.of(), Map.of()); // S2: everything plain, secret visible
    var frame = computation.begin(7, REQUEST, "reader");
    clearInvocations(policies);
    var outcome = computation.complete(frame);
    assertThat(outcome.response().rows()).singleElement()
        .satisfies(row -> assertThat(row.get("secret")).isEqualTo("s3cr3t"));
    verify(policies, never()).mask("s3cr3t", "FULL"); // different state, different real behavior
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
  }

  // Group 5a: after the mapping, a real downstream version fact changes so the F stamp differs;
  // requireSame (the real one) rejects, no result is returned.
  @Test void downstreamVersionDriftAfterMappingIsRejectedByTheRealRequireSame() {
    var frame = computation.begin(7, REQUEST, "reader");
    when(routing.resolveForPlan(scoped))
        .thenReturn(new DatasetRoutingService.PlannedRoute(
            new Resolution(RESOLVED.status(), ROUTE, BINDING, List.of(), List.of(), Map.of("route", 1L)),
            ConnectorType.MYSQL, 10));
    assertThatThrownBy(() -> computation.complete(frame))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("已变更");
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(policies).mask("s3cr3t", "FULL"); // the mapping really completed under S1
    verify(routing, times(2)).resolveForPlan(scoped); // the F prepare really ran
  }

  // Group 5b: after the mapping, the real planner's authorization dependency refuses the F
  // prepare; the original failure propagates and no response exists.
  @Test void authorizationRevokedAfterMappingPropagatesTheOriginalFailureWithoutAResponse() {
    var frame = computation.begin(7, REQUEST, "reader");
    doThrow(new AccessDeniedException("revoked")).when(authorization).requireForPlan(7, CONTEXT);
    assertThatThrownBy(() -> computation.complete(frame))
        .isInstanceOf(AccessDeniedException.class).hasMessage("revoked");
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(policies).mask("s3cr3t", "FULL");
    // the F prepare is refused at its authorization gate, before its routing resolution
    verify(routing, times(1)).resolveForPlan(scoped);
  }

  // Group 6a: the source read fails with its original cause; no retry, no second read, no result.
  @Test void sourceFailurePropagatesWithItsOriginalCauseAndIsNeverRetried() {
    when(access.read(eq(2L), any(), eq("reader"))).thenThrow(new IllegalStateException("db down"));
    var frame = computation.begin(7, REQUEST, "reader");
    assertThatThrownBy(() -> computation.complete(frame))
        .isInstanceOf(IllegalStateException.class).hasMessage("db down");
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(policies, never()).mask(any(), any());
    verify(routing, times(1)).resolveForPlan(scoped); // F never ran
  }

  // Group 6b: a policy failure during the A capture propagates from begin with zero source reads.
  @Test void captureFailureAtBeginPropagatesWithoutAnySourceRead() {
    doThrow(new IllegalStateException("policy store down")).when(policies).decide(anyString(), anyString(), any());
    assertThatThrownBy(() -> computation.begin(7, REQUEST, "reader"))
        .isInstanceOf(IllegalStateException.class).hasMessage("policy store down");
    verifyNoInteractions(access);
  }

  // Group 6c: a policy failure during the E capture propagates after exactly one read; the
  // mapping, F and the freeze never run.
  @Test void captureFailureAtEPropagatesAfterExactlyOneReadWithoutMapping() {
    var frame = computation.begin(7, REQUEST, "reader");
    doThrow(new IllegalStateException("policy store down")).when(policies).decide(anyString(), anyString(), any());
    assertThatThrownBy(() -> computation.complete(frame))
        .isInstanceOf(IllegalStateException.class).hasMessage("policy store down");
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(routing, times(1)).resolveForPlan(scoped);
    verify(policies, never()).mask(any(), any());
  }

  // Group 6d: a mapping failure (the real mask engine breaks mid-translation) propagates without
  // retry, a second read or any result.
  @Test void mappingFailurePropagatesWithoutRetryOrAResult() {
    doThrow(new IllegalStateException("mask engine down")).when(policies).mask(any(), any());
    var frame = computation.begin(7, REQUEST, "reader");
    assertThatThrownBy(() -> computation.complete(frame))
        .isInstanceOf(IllegalStateException.class).hasMessage("mask engine down");
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(routing, times(1)).resolveForPlan(scoped);
  }

  // Group 6e: a policy failure during the F capture, after a successful real mapping and the F
  // prepare, propagates unchanged.
  @Test void captureFailureAtFAfterSuccessfulMappingPropagates() {
    DatasetResultMapper spyMapper = spy(mapper);
    var withSpy = new PreviewCacheComputation(planner, access, spyMapper, fieldAccess, policies);
    doAnswer(call -> {
      ReadResult result = (ReadResult) call.callRealMethod();
      doThrow(new IllegalStateException("policy store down")).when(policies).decide(anyString(), anyString(), any());
      return result;
    }).when(spyMapper).map(any(), any(), any(), any());
    var frame = withSpy.begin(7, REQUEST, "reader");
    assertThatThrownBy(() -> withSpy.complete(frame))
        .isInstanceOf(IllegalStateException.class).hasMessage("policy store down");
    verify(access, times(1)).read(eq(2L), any(), eq("reader"));
    verify(spyMapper, times(1)).map(any(), any(), any(), any()); // mapping completed first
    verify(routing, times(2)).resolveForPlan(scoped); // the F prepare ran before the capture
  }

  // Group 7a: O2 via narrowed limits — the payload stays complete, never truncated.
  @Test void narrowedLimitsYieldShareOnlyWithACompleteUntruncatedPayload() {
    when(access.read(eq(2L), any(), eq("reader"))).thenReturn(new ReadResult(List.of(),
        List.of(sourceRow("ann", null), sourceRow("bob", null), sourceRow("cid", null)), true, "PREVIEW_LIMIT", 7));
    var narrowed = new PreviewCacheComputation(planner, access, mapper, fieldAccess, policies,
        new PreviewCacheValueCodec.Limits(2, PreviewCacheValueCodec.DEFAULT_MAX_BYTES));
    var frame = narrowed.begin(7, REQUEST, "reader");
    var outcome = narrowed.complete(frame);
    assertThat(outcome.classification().kind()).isEqualTo(PreviewCacheValueCodec.OutcomeKind.SHARE_ONLY);
    assertThat(outcome.classification().storageEligible()).isFalse();
    assertThat(outcome.classification().payload()).isNotNull();
    assertThat(outcome.classification().payload().rows()).hasSize(3); // complete, no truncation
    assertThat(outcome.response().rows()).hasSize(3); // the local response is equally complete
    assertThat(outcome.response().truncated()).isTrue();
    assertThat(outcome.response().elapsedMs()).isEqualTo(7);
  }

  // Group 7b: O3 — a foreign value in one row keeps the legal local response, provides no
  // payload, and never stringifies the foreign object.
  @Test void foreignValueYieldsNoPayloadButKeepsTheLocalResponseWithoutStringifying() {
    Object poison = new Object() {
      @Override public String toString() { throw new AssertionError("域外对象不得被字符串化"); }
    };
    when(access.read(eq(2L), any(), eq("reader"))).thenReturn(sourceResult(sourceRow("ann", poison)));
    var frame = computation.begin(7, REQUEST, "reader");
    var outcome = computation.complete(frame); // must not throw despite the foreign value
    assertThat(outcome.classification().kind()).isEqualTo(PreviewCacheValueCodec.OutcomeKind.NOT_SHAREABLE);
    assertThat(outcome.classification().payload()).isNull();
    assertThat(outcome.response().rows().get(0).get("nick")).isSameAs(poison); // local response kept
    assertThat(outcome.response().completeness()).isEqualTo("COMPLETE"); // five components faithful
    assertThat(frame.toString()).doesNotContain("ann").doesNotContain("s3cr3t"); // redacted frames
    assertThat(outcome.toString()).doesNotContain("ann").doesNotContain("s3cr3t");
  }

  // Group 8a: aggregation is refused before any prepare, with zero source reads.
  @Test void aggregationRequestsAreRefusedBeforeAnyPrepareOrSourceRead() {
    var aggregate = new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 10,
        new Aggregation(List.of("name"), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null))));
    assertThatThrownBy(() -> computation.begin(7, aggregate, "reader"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("非聚合");
    verifyNoInteractions(access, routing, catalog, authorization);
  }

  // Group 8b: incomplete inputs fail explicitly at the module boundary.
  @Test void incompleteInputsAreRejectedExplicitly() {
    assertThatThrownBy(() -> computation.begin(7, null, "reader")).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> computation.begin(7, REQUEST, null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> computation.begin(7, new PreviewRequest(null, List.of("name"), List.of(), List.of(), 10), "reader"))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> computation.begin(7, new PreviewRequest(CONTEXT, null, List.of(), List.of(), 10), "reader"))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> computation.complete(null)).isInstanceOf(NullPointerException.class);
    verifyNoInteractions(access);
  }

  // Group 8c: the frame binds a defensive copy of the request lists; caller-side mutations
  // after begin never reach the completion step.
  @Test void frameBindsADefensiveCopyOfTheRequestLists() {
    var mutableFields = new ArrayList<>(List.of("name", "secret", "amount", "nick"));
    var mutable = new PreviewRequest(CONTEXT, mutableFields,
        List.of(new Filter("note", Operator.EQ, "x")), List.of(), 10);
    var frame = computation.begin(7, mutable, "reader");
    mutableFields.add("ghost");
    assertThat(frame.request().fields()).containsExactly("name", "secret", "amount", "nick");
    assertThatThrownBy(() -> frame.request().fields().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    var outcome = computation.complete(frame);
    assertThat(outcome.response().fields()).extracting(Field::name)
        .containsExactly("name", "secret", "amount", "nick");
  }
}
