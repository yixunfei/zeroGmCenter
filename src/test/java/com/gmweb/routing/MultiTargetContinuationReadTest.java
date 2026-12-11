package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetState;
import com.gmweb.routing.MultiTargetFieldSets.TargetFieldSets;
import com.gmweb.routing.MultiTargetPlan.Dependency;
import com.gmweb.routing.MultiTargetPlan.FrozenVersions;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.QuerySnapshot;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetReadResult.TargetReadState;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import com.gmweb.service.FieldPolicyService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * H05-MULTI-TARGET-READ-CONTINUATION R1: the same-planId continuation pages of the multi-target preview.
 *
 * <p>Only the row phase is real here: plan and describe evidence stay frozen mocks exactly like the accepted
 * ORDERED/DEDUP/EXECUTION slices. The tests pin the page contract (PREVIEW_PAGE with a token/page continuation and
 * a cumulative totalOutputRows), the frozen cross-page state (the probed or buffered head is charged raw once and
 * output once when it is really committed; the EXPLICIT_KEY seen-key state is never reset between pages), the page
 * sequence as a one-shot consumable order, the owner check, the single terminal per planId and the UNORDERED serial
 * target order that keeps not-entered targets NOT_RUN across pages.</p>
 */
class MultiTargetContinuationReadTest {
  private static final long DATASET_ID = 7L;
  private static final long CONNECTION_0 = 101L;
  private static final long CONNECTION_1 = 102L;
  private static final long ROUTE_0 = 21L;
  private static final long ROUTE_1 = 22L;
  private static final long BINDING_0 = 1L;
  private static final long BINDING_1 = 2L;
  private static final long DATASET_VERSION = 30L;
  private static final long ROUTE_VERSION = 31L;
  private static final long BINDING_VERSION = 32L;
  private static final long CONNECTION_VERSION = 40L;
  private static final String POLICY_STAMP = "policy-stamp-v1";
  private static final String SORT_PHYSICAL_0 = "score0";
  private static final String SORT_PHYSICAL_1 = "score1";
  private static final String KEY_PHYSICAL_0 = "pid0";
  private static final String KEY_PHYSICAL_1 = "pid1";
  private static final Context CONTEXT_0 = new Context(5L, "cn", "all", null);
  private static final Context CONTEXT_1 = new Context(5L, "eu", "all", null);

  private final MultiTargetPlanner planner = mock(MultiTargetPlanner.class);
  private final MultiTargetDescriber describer = mock(MultiTargetDescriber.class);
  private final DataConnectionService connections = mock(DataConnectionService.class);
  private final AuditService auditService = mock(AuditService.class);
  private final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
  private final DatasetRoutingService routing = mock(DatasetRoutingService.class);
  private final DatasetResultMapper results = mock(DatasetResultMapper.class);
  private final DatasetAuthorization datasetAuthorization = mock(DatasetAuthorization.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final DatasetFieldAccess access = mock(DatasetFieldAccess.class);
  private final ObjectMapper json = new ObjectMapper();

  private final ConnectorSessions.Lease lease0 = mock(ConnectorSessions.Lease.class);
  private final ConnectorSessions.Lease lease1 = mock(ConnectorSessions.Lease.class);
  private final DataConnector.Session session0 = mock(DataConnector.Session.class);
  private final DataConnector.Session session1 = mock(DataConnector.Session.class);

  private MultiTargetReadRunner runner;
  private MultiTargetPreviewSessions sessions;

  @BeforeEach void setUp() {
    MultiTargetAudit audit = new MultiTargetAudit(auditService);
    sessions = new MultiTargetPreviewSessions(audit);
    runner = new MultiTargetReadRunner(planner, describer, connections, audit, catalog, routing, results,
        datasetAuthorization, authorization, policies, access, json, sessions);
    SecurityContextHolder.getContext().setAuthentication(
        new TestingAuthenticationToken("operator", "n/a", "query:read"));
    doNothing().when(authorization).require(any(), anyString());
    doNothing().when(datasetAuthorization).require(anyLong(), any());
    when(access.resource(DATASET_ID)).thenReturn("dataset/7");
    when(results.datasetPolicyStamp(any())).thenReturn(POLICY_STAMP);
    when(policies.decide(anyString(), anyString(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, false, null, "default"));
    when(catalog.require(DATASET_ID)).thenReturn(dataset());
    when(catalog.view(any(Dataset.class))).thenReturn(datasetView());
    when(routing.resolve(DATASET_ID, CONTEXT_0)).thenReturn(resolved(0));
    when(routing.resolve(DATASET_ID, CONTEXT_1)).thenReturn(resolved(1));
    when(connections.require(CONNECTION_0)).thenReturn(connection());
    when(connections.require(CONNECTION_1)).thenReturn(connection());
    when(connections.lease(CONNECTION_0)).thenReturn(lease0);
    when(connections.lease(CONNECTION_1)).thenReturn(lease1);
    when(lease0.session()).thenReturn(session0);
    when(lease1.session()).thenReturn(session1);
  }

  @AfterEach void tearDown() {
    sessions.shutdown();
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  // ------------------------------------------------------------------ fixtures

  private static MultiTargetReadRequest orderedRequest(int limit) {
    return orderedRequest(limit, List.of("player_id"), null);
  }

  private static MultiTargetReadRequest orderedRequest(int limit, List<String> stableKey, List<String> dedupKeys) {
    ExpectedVersions versions =
        new ExpectedVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    return new MultiTargetReadRequest(DATASET_ID,
        List.of(new TargetRef(ROUTE_0, BINDING_0, CONTEXT_0, versions),
            new TargetRef(ROUTE_1, BINDING_1, CONTEXT_1, versions)),
        List.of("player_id"), List.of(), List.of(new Sort("score", false)), limit, ReadMode.ORDERED,
        dedupKeys == null ? DedupMode.NONE : DedupMode.EXPLICIT_KEY, stableKey, dedupKeys);
  }

  private static MultiTargetReadRequest unorderedRequest(int limit) {
    ExpectedVersions versions =
        new ExpectedVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    return new MultiTargetReadRequest(DATASET_ID,
        List.of(new TargetRef(ROUTE_0, BINDING_0, CONTEXT_0, versions),
            new TargetRef(ROUTE_1, BINDING_1, CONTEXT_1, versions)),
        List.of("player_id"), List.of(), List.of(), limit, ReadMode.UNORDERED, DedupMode.NONE, null, null);
  }

  private Plan plan(MultiTargetReadRequest request) {
    FrozenVersions versions =
        new FrozenVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    TargetPlan target0 = new TargetPlan(0, "t0", ROUTE_0, BINDING_0, CONTEXT_0, "live", "player_s0",
        List.of(), versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_0, BINDING_0, CONNECTION_0, versions, POLICY_STAMP, true), binding0());
    TargetPlan target1 = new TargetPlan(1, "t1", ROUTE_1, BINDING_1, CONTEXT_1, "live", "player_s1",
        List.of(), versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_1, BINDING_1, CONNECTION_1, versions, POLICY_STAMP, true), binding1());
    boolean ordered = request.mode() == ReadMode.ORDERED;
    QuerySnapshot query = new QuerySnapshot(List.of("player_id"), List.of(),
        ordered ? List.of(new Sort("score", false)) : List.of(), request.limit(),
        ordered ? request.stableKey() : List.of(), request.dedupKeys() == null ? List.of() : request.dedupKeys());
    return new Plan("mtp-c1", DATASET_ID, "players", "players", "PLANNED", "ALL_REQUIRED_FAIL_CLOSED", query,
        List.of(target0, target1), "digest", Instant.EPOCH, request.mode(), request.dedup());
  }

  private static BindingView binding0() {
    return new BindingView(BINDING_0, DATASET_ID, CONNECTION_0, "b0", "live", "player_s0",
        List.of(new FieldMapping("player_id", KEY_PHYSICAL_0), new FieldMapping("score", SORT_PHYSICAL_0)),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
  }

  private static BindingView binding1() {
    return new BindingView(BINDING_1, DATASET_ID, CONNECTION_1, "b1", "live", "player_s1",
        List.of(new FieldMapping("player_id", KEY_PHYSICAL_1), new FieldMapping("score", SORT_PHYSICAL_1)),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
  }

  private static Dataset dataset() {
    Dataset dataset = new Dataset();
    dataset.setId(DATASET_ID);
    dataset.setGameId(5L);
    dataset.setVersion(DATASET_VERSION);
    return dataset;
  }

  private static DatasetView datasetView() {
    return new DatasetView(DATASET_ID, 5L, "players", "players", List.of(), DATASET_VERSION);
  }

  private static Resolution resolved(int ordinal) {
    long routeId = ordinal == 0 ? ROUTE_0 : ROUTE_1;
    long bindingId = ordinal == 0 ? BINDING_0 : BINDING_1;
    long connectionId = ordinal == 0 ? CONNECTION_0 : CONNECTION_1;
    RouteView route = new RouteView(routeId, DATASET_ID, bindingId, "r", null, 0, true, ROUTE_VERSION);
    BindingView binding = ordinal == 0 ? binding0() : binding1();
    return new Resolution("RESOLVED", route, binding, List.of(), List.of(),
        Map.of("dataset", DATASET_VERSION, "route", ROUTE_VERSION, "binding", BINDING_VERSION,
            "connection", CONNECTION_VERSION));
  }

  private static DataSource connection() {
    DataSource source = new DataSource();
    source.setConfigVersion(CONNECTION_VERSION);
    source.setEnabled(true);
    return source;
  }

  private static TargetFieldSets orderedSets(int ordinal) {
    String key = ordinal == 0 ? KEY_PHYSICAL_0 : KEY_PHYSICAL_1;
    String sort = ordinal == 0 ? SORT_PHYSICAL_0 : SORT_PHYSICAL_1;
    return new TargetFieldSets(ordinal, List.of(key, sort), List.of(key, sort),
        List.of("player_id", "__gm_target"), List.of(sort), List.of(key), List.of(key));
  }

  private static TargetFieldSets unorderedSets(int ordinal) {
    String key = ordinal == 0 ? KEY_PHYSICAL_0 : KEY_PHYSICAL_1;
    return new TargetFieldSets(ordinal, List.of(key), List.of(key), List.of("player_id", "__gm_target"),
        List.of(), List.of(), List.of());
  }

  private static TargetEvidence evidence(int ordinal, boolean ordered) {
    String key = ordinal == 0 ? KEY_PHYSICAL_0 : KEY_PHYSICAL_1;
    List<ColumnEvidence> columns = ordered
        ? List.of(new ColumnEvidence(ordinal, "player_id", key, ValueType.INTEGER, null, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(ordinal, "score", ordinal == 0 ? SORT_PHYSICAL_0 : SORT_PHYSICAL_1, ValueType.INTEGER,
                null, false, true, Instant.EPOCH, CONNECTION_VERSION))
        : List.of(new ColumnEvidence(ordinal, "player_id", key, ValueType.INTEGER, null, false, true, Instant.EPOCH,
            CONNECTION_VERSION));
    List<String> compile = ordered ? List.of(key, ordinal == 0 ? SORT_PHYSICAL_0 : SORT_PHYSICAL_1) : List.of(key);
    List<String> stable = ordered ? List.of(key) : List.of();
    return new TargetEvidence(ordinal, TargetState.DESCRIBED, 1, 0, columns, compile, compile, stable);
  }

  private void wire(MultiTargetReadRequest request) {
    boolean ordered = request.mode() == ReadMode.ORDERED;
    when(planner.plan(any())).thenReturn(plan(request));
    doAnswer(invocation -> new MultiTargetDescribeBudget(invocation.getArgument(1, Duration.class),
        MultiTargetReadRunner.RAW_BYTE_POOL, invocation.getArgument(3, AtomicBoolean.class)))
        .when(describer).budget(any(), any(), anyInt(), any());
    when(describer.describeForRead(any(), any(), any(), eq(true)))
        .thenReturn(new MultiTargetDescriber.MultiTargetDescribeOutcome(null, null,
            List.of(evidence(0, true), evidence(1, true)), 2,
            List.of(orderedSets(0), orderedSets(1)), 2));
    when(describer.describeForRead(any(), any(), any()))
        .thenReturn(new MultiTargetDescriber.MultiTargetDescribeOutcome(null, null,
            List.of(evidence(0, false), evidence(1, false)), 2,
            List.of(unorderedSets(0), unorderedSets(1)), 0));
  }

  private static Map<String, Object> row(int ordinal, Object score, Object key) {
    Map<String, Object> row = new LinkedHashMap<>();
    if (score != null) row.put(ordinal == 0 ? SORT_PHYSICAL_0 : SORT_PHYSICAL_1, score);
    row.put(ordinal == 0 ? KEY_PHYSICAL_0 : KEY_PHYSICAL_1, key);
    return row;
  }

  private static Map<String, Object> keyRow(int ordinal, Object key) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put(ordinal == 0 ? KEY_PHYSICAL_0 : KEY_PHYSICAL_1, key);
    return row;
  }

  private static Map<String, Object>[] rows(int ordinal, int count) {
    @SuppressWarnings("unchecked") Map<String, Object>[] rows = new Map[count];
    for (int i = 0; i < count; i++) rows[i] = row(ordinal, i, i + 1);
    return rows;
  }

  /** A cursor answering the explicit sequence in order; past the last answer the route is drained. */
  private static QueryCursor cursorOf(DataConnector.Session session, Map<String, Object>... answers) {
    QueryCursor cursor = mock(QueryCursor.class);
    AtomicInteger index = new AtomicInteger();
    try {
      when(cursor.next()).thenAnswer(invocation -> {
        int position = index.getAndIncrement();
        return position < answers.length ? answers[position] : null;
      });
      doAnswer(invocation -> cursor).when(session).openVerifiedCursor(any(), any(), any(), any());
    } catch (Exception impossible) {
      throw new IllegalStateException(impossible);
    }
    return cursor;
  }

  private static List<Object> ids(MultiTargetReadResult result) {
    return result.rows().stream().map(row -> row.get("player_id")).toList();
  }

  private List<String> pageRecords() {
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, atLeastOnce()).record(anyString(), eq("MULTI_TARGET_PREVIEW_PAGE"), eq("7"), detail.capture());
    return detail.getAllValues().stream().filter(value -> value.contains("code=PAGE_DELIVERED")).toList();
  }

  // ------------------------------------------------------------------ two-page ORDERED + NONE

  @Test void twoPageOrderedMergeContinuesWithTheFrozenPlanAndChargesTheHeadOnce() throws Exception {
    MultiTargetReadRequest request = orderedRequest(2);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 3, 13), row(0, 5, 15));
    QueryCursor cursor1 = cursorOf(session1, row(1, 2, 12), row(1, 4, 14));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());

    // Page 1: rows 11 (t0) and 12 (t1) delivered; the window filled, 13 was refetched into the t0 head and the
    // probe found it buffered - no further scan, so t1's refill is deferred to page 2.
    assertThat(page1.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
    assertThat(page1.continuationSupported()).isTrue();
    assertThat(page1.completeness()).isEqualTo(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW);
    assertThat(page1.exportable()).isFalse();
    assertThat(ids(page1)).containsExactly(11, 12);
    assertThat(page1.hasMore()).isTrue();
    assertThat(page1.rawRows()).isEqualTo(3);
    assertThat(page1.outputRows()).isEqualTo(2);
    assertThat(page1.totalOutputRows()).isEqualTo(2);
    assertThat(page1.continuation()).isNotNull();
    assertThat(page1.continuation().page()).isEqualTo(1);
    assertThat(page1.continuation().nextPage()).isEqualTo(2);
    assertThat(page1.continuation().token()).isNotBlank();
    verify(cursor0, times(2)).next();
    verify(cursor1, times(1)).next();

    String token = page1.continuation().token();
    MultiTargetReadResult page2 = runner.nextPage(DATASET_ID, token, 2);

    // Page 2: the cached head 13 commits first without a second raw charge, then 14; 15 stays the cached head.
    assertThat(page2.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
    assertThat(page2.hasMore()).isTrue();
    assertThat(page2.continuation()).isNotNull();
    assertThat(page2.continuation().page()).isEqualTo(2);
    assertThat(page2.continuation().nextPage()).isEqualTo(3);
    assertThat(ids(page2)).containsExactly(13, 14);
    assertThat(page2.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 1);
    assertThat(page2.rawRows()).isEqualTo(5);
    assertThat(page2.outputRows()).isEqualTo(2);
    assertThat(page2.totalOutputRows()).isEqualTo(4);

    MultiTargetReadResult page3 = runner.nextPage(DATASET_ID, token, 3);

    // Page 3: the head 15 commits (already raw-charged), both cursors drain, the plan ends restricted.
    assertThat(page3.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED);
    assertThat(page3.hasMore()).isFalse();
    assertThat(page3.continuation()).isNull();
    assertThat(ids(page3)).containsExactly(15);
    assertThat(page3.rawRows()).isEqualTo(5);
    assertThat(page3.outputRows()).isEqualTo(1);
    assertThat(page3.totalOutputRows()).isEqualTo(5);
    // Each resource is closed exactly once, only at the real end of the plan.
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    // Exactly one page-level record per delivered page and exactly one terminal record for the whole plan.
    assertThat(pageRecords()).hasSize(2);
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_PREVIEW_FINISHED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_COMPLETED"), anyString(), anyString());
  }

  @Test void pageSequenceIsConsumedOnceAndForeignCallersAreRefused() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    String token = page1.continuation().token();

    // Replay, skip and unknown token: stable 409 rejections with zero lease and zero row query.
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, token, 1))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, token, 3))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, "mtp-no-such-token", 2))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    // Every replay/skip/unknown refusal ran zero lease: only page 1's two route leases exist in total.
    verify(connections, times(2)).lease(anyLong());

    // A different tenant than the opener is the existing 403 authorization code.
    TenantContext.set(999L);
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, token, 2))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.FORBIDDEN.code());
    TenantContext.clear();

    // A next while another page is being read (the CAS is already taken) is refused, never delivered twice.
    assertThat(sessions.beginRead(sessions.resolve(token))).isTrue();
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, token, 2))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    sessions.endRead(sessions.resolve(token));

    // The real page 2 still works afterwards, then page 3 ends the plan and the pointer is dead.
    MultiTargetReadResult page2 = runner.nextPage(DATASET_ID, token, 2);
    assertThat(page2.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
    MultiTargetReadResult page3 = runner.nextPage(DATASET_ID, token, 3);
    assertThat(page3.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED);
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, token, 4))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
  }

  // ------------------------------------------------------------------ UNORDERED continuation

  @Test void unorderedContinuationKeepsTheSerialTargetOrderAndNeverReplans() throws Exception {
    MultiTargetReadRequest request = unorderedRequest(2);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, keyRow(0, 11), keyRow(0, 12), keyRow(0, 13));
    QueryCursor cursor1 = cursorOf(session1, keyRow(1, 14));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(page1.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
    assertThat(ids(page1)).containsExactly(11, 12);
    assertThat(page1.hasMore()).isTrue();
    // Target 1 never entered the row phase on page 1 and stays NOT_RUN.
    assertThat(page1.targets()).extracting(t -> t.state()).containsExactly(TargetReadState.READ,
        TargetReadState.NOT_RUN);
    verify(planner, times(1)).plan(any());

    MultiTargetReadResult page2 = runner.nextPage(DATASET_ID, page1.continuation().token(), 2);

    assertThat(page2.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED);
    assertThat(ids(page2)).containsExactly(13, 14);
    assertThat(page2.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 1);
    assertThat(page2.targets()).extracting(t -> t.rowQueries()).containsExactly(1, 1);
    // The frozen plan was never rebuilt and fields were never asked again.
    verify(planner, times(1)).plan(any());
    verify(describer, times(1)).describeForRead(any(), any(), any());
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
  }

  // ------------------------------------------------------------------ ORDERED + EXPLICIT_KEY across pages

  @Test void explicitKeyStateSurvivesAcrossPagesAndCrossTargetDuplicatesStayRawOnly() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1, List.of("player_id"), List.of("player_id"));
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, keyRow(0, 11), keyRow(0, 12));
    QueryCursor cursor1 = cursorOf(session1, keyRow(1, 12));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(ids(page1)).containsExactly(11);
    assertThat(page1.hasMore()).isTrue();
    assertThat(page1.seenKeys()).isEqualTo(2);
    assertThat(page1.dedupProbeDropped()).isEqualTo(0);

    MultiTargetReadResult page2 = runner.nextPage(DATASET_ID, page1.continuation().token(), 2);

    // The seen-key state is not reset: the committed probe head 12 is delivered without a second key check, and
    // t1's cross-target duplicate 12 hits the seen key at the page-end probe - dropped raw-only through the probe
    // channel, never entering the output window, and the sources are proven drained so the plan ends.
    assertThat(page2.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED);
    assertThat(ids(page2)).containsExactly(12);
    assertThat(page2.dedupDropped()).isEqualTo(0);
    assertThat(page2.dedupProbeDropped()).isEqualTo(1);
    assertThat(page2.seenKeys()).isEqualTo(2);
    assertThat(page2.rawRows()).isEqualTo(3);
    assertThat(page2.outputRows()).isEqualTo(1);
    assertThat(page2.totalOutputRows()).isEqualTo(2);
  }

  // ------------------------------------------------------------------ cancellation keeps the delivered pages

  @Test void cancellationBetweenPagesEndsThePlanWithOneTerminalAndTheHeadIsNotCharged() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    AtomicBoolean cancelled = new AtomicBoolean();
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), cancelled);
    assertThat(page1.hasMore()).isTrue();

    cancelled.set(true);
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, page1.continuation().token(), 2))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CANCELLED.code());

    // The delivered page 1 is not retracted; every resource is closed exactly once and exactly one terminal record
    // marks the plan; the session is gone afterwards.
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_FAILED"), anyString(), anyString());
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, page1.continuation().token(), 2))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
  }

  // ------------------------------------------------------------------ R2 dataset-path binding (H05-CONTINUATION-DATASET-PATH-01)

  @Test void nextOnAForeignDatasetPathIsRefusedBeforeAnyLeaseOrRowQuery() throws Exception {
    MultiTargetReadRequest request = orderedRequest(2);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 3, 13), row(0, 5, 15));
    QueryCursor cursor1 = cursorOf(session1, row(1, 2, 12), row(1, 4, 14));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    String token = page1.continuation().token();

    // The token presented on a foreign dataset path (id 999) is the stable 409 continuation code: the refusal
    // happens before the CAS and the page, so no re-plan, no re-describe, no lease and no row query ran.
    assertThatThrownBy(() -> runner.nextPage(999L, token, 2))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    verify(planner, times(1)).plan(any());
    verify(describer, times(1)).describeForRead(any(), any(), any(), eq(true));
    verify(connections, times(2)).lease(anyLong());
    verify(cursor0, times(2)).next();
    verify(cursor1, times(1)).next();

    // The correct path id keeps the existing behaviour; the pointer survived the refusal untouched.
    MultiTargetReadResult page2 = runner.nextPage(DATASET_ID, token, 2);
    assertThat(page2.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
    assertThat(ids(page2)).containsExactly(13, 14);
  }

  // ------------------------------------------------------------------ R2 repository abandon closes resources (H05-CONTINUATION-RESOURCE-CLOSE-01)

  @Test void idleSweepClosesEverySlotOnceBeforeTheSingleCancelledTerminal() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(page1.hasMore()).isTrue();
    String token = page1.continuation().token();

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      sessions.sweep();
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }

    // Cursor then lease, slot by slot, every resource exactly once, and the close completes before the audit.
    InOrder order = inOrder(cursor0, lease0, cursor1, lease1, auditService);
    order.verify(cursor0).close();
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_FAILED"), anyString(), anyString());
    assertThat(pageRecords()).hasSize(1);

    // The session is gone and stays gone: shutdown adds no second close and no second terminal.
    assertThatThrownBy(() -> sessions.resolve(token))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    sessions.shutdown();
    verify(cursor0, times(1)).close();
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
  }

  @Test void shutdownCancelsEveryStillLivePlanOncePerSlotAndStaysIdempotent() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursorA0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursorA1 = cursorOf(session1, row(1, 3, 13));
    MultiTargetReadResult pageA = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(pageA.hasMore()).isTrue();

    // A second live session on fresh route leases and cursors.
    ConnectorSessions.Lease leaseB0 = mock(ConnectorSessions.Lease.class);
    ConnectorSessions.Lease leaseB1 = mock(ConnectorSessions.Lease.class);
    when(leaseB0.session()).thenReturn(session0);
    when(leaseB1.session()).thenReturn(session1);
    when(connections.lease(CONNECTION_0)).thenReturn(leaseB0);
    when(connections.lease(CONNECTION_1)).thenReturn(leaseB1);
    QueryCursor cursorB0 = cursorOf(session0, row(0, 5, 15), row(0, 7, 17));
    QueryCursor cursorB1 = cursorOf(session1, row(1, 6, 16));
    MultiTargetReadResult pageB = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(pageB.hasMore()).isTrue();

    sessions.shutdown();

    InOrder orderA = inOrder(cursorA0, lease0, cursorA1, lease1);
    orderA.verify(cursorA0).close();
    orderA.verify(lease0).close();
    orderA.verify(cursorA1).close();
    orderA.verify(lease1).close();
    InOrder orderB = inOrder(cursorB0, leaseB0, cursorB1, leaseB1);
    orderB.verify(cursorB0).close();
    orderB.verify(leaseB0).close();
    orderB.verify(cursorB1).close();
    orderB.verify(leaseB1).close();
    verify(auditService, times(2)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());

    // Idempotent: the second shutdown closes nothing again and writes no second terminal.
    sessions.shutdown();
    verify(cursorA0, times(1)).close();
    verify(leaseB1, times(1)).close();
    verify(auditService, times(2)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    assertThatThrownBy(() -> sessions.resolve(pageA.continuation().token()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    assertThatThrownBy(() -> sessions.resolve(pageB.continuation().token()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
  }

  @Test void expiredNextClosesBeforeTheSingleCancelledTerminalAndRefusesWithIt() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    String token = page1.continuation().token();

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      assertThatThrownBy(() -> runner.nextPage(DATASET_ID, token, 2))
          .isInstanceOf(MultiTargetRejection.class)
          .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }

    InOrder order = inOrder(cursor0, lease0, cursor1, lease1, auditService);
    order.verify(cursor0).close();
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    // Zero lease beyond page 1's two: the expired next itself never opened a cursor.
    verify(connections, times(2)).lease(anyLong());
  }

  @Test void sweepCloseFailureClosesTheRestOnceWritesTheSingleTerminalAndSurfaces() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(page1.hasMore()).isTrue();
    IllegalStateException closeFailure = new IllegalStateException("cursor-0 already gone");
    doThrow(closeFailure).when(cursor0).close();

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      // The failure is never swallowed: it surfaces to the sweep caller as its own primary fact.
      assertThatThrownBy(() -> sessions.sweep()).isSameAs(closeFailure);
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }

    // The failure skipped nothing: lease0, cursor1 and lease1 still closed exactly once, and the single
    // CANCELLED terminal was still written after the closes - no FAILED terminal and no second record.
    InOrder order = inOrder(lease0, cursor1, lease1, auditService);
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(lease0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease1, times(1)).close();
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_FAILED"), anyString(), anyString());
    assertThatThrownBy(() -> sessions.resolve(page1.continuation().token()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
  }

  @Test void expiredNextCarriesTheCloseFailureSuppressedOnTheStableRefusal() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    IllegalStateException closeFailure = new IllegalStateException("cursor-1 already gone");
    doThrow(closeFailure).when(cursor1).close();

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      // The stable 409 refusal stays the caller-visible answer; the close failure rides it suppressed, never
      // swallowed and never answered by a second terminal.
      MultiTargetRejection refusal = org.assertj.core.api.Assertions.catchThrowableOfType(
          () -> runner.nextPage(DATASET_ID, page1.continuation().token(), 2), MultiTargetRejection.class);
      assertThat(refusal.code()).isEqualTo(Code.CONTINUATION_INVALID.code());
      assertThat(refusal.getSuppressed()).containsExactly(closeFailure);
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }

    // cursor0 closed before its lease, cursor1's failure skipped nothing (lease1 still closed once), one terminal.
    InOrder order = inOrder(cursor0, lease0, cursor1, lease1, auditService);
    order.verify(cursor0).close();
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
  }

  @Test void cancelledAuditFailurePropagatesRawWithoutSkippingClosesOrWritingASecondTerminal() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(page1.hasMore()).isTrue();
    RuntimeException auditFailure = new IllegalStateException("audit store down");
    doThrow(auditFailure).when(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      // The audit store's own failure propagates raw; the closes already happened before it.
      assertThatThrownBy(() -> sessions.sweep()).isSameAs(auditFailure);
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease1, times(1)).close();
    // Exactly one terminal attempt, no second record, and the dead session is not resurrected by a retry.
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    sessions.shutdown();
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(cursor0, times(1)).close();
  }

  @Test void sweepSkipsTheEntryWhileItsCasIsHeldAndCollectsItInTheNextRound() throws Exception {
    MultiTargetReadRequest request = orderedRequest(2);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 3, 13), row(0, 5, 15));
    QueryCursor cursor1 = cursorOf(session1, row(1, 2, 12), row(1, 4, 14));

    MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    String token = page1.continuation().token();

    // A page is executing (the entry CAS is taken): the sweep loses the race and closes nothing, writes nothing.
    MultiTargetPreviewSessions.Entry entry = sessions.resolve(token);
    assertThat(sessions.beginRead(entry)).isTrue();
    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      sessions.sweep();
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }
    verify(cursor0, never()).close();
    verify(lease0, never()).close();
    verify(cursor1, never()).close();
    verify(lease1, never()).close();
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_CANCELLED"), anyString(), anyString());

    // The in-flight page is unharmed and still delivered; afterwards the next sweep round collects the plan.
    sessions.endRead(entry);
    MultiTargetReadResult page2 = runner.nextPage(DATASET_ID, token, 2);
    assertThat(page2.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
    assertThat(ids(page2)).containsExactly(13, 14);

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      sessions.sweep();
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }
    InOrder order = inOrder(cursor0, lease0, cursor1, lease1, auditService);
    order.verify(cursor0).close();
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(cursor0, times(1)).close();
    verify(lease1, times(1)).close();
    assertThat(pageRecords()).hasSize(2);
  }

  @Test void shutdownHandsOffAnInFlightPageBeforeReturningAndTerminalizing() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));
    MultiTargetReadResult page = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    MultiTargetPreviewSessions.Entry entry = sessions.resolve(page.continuation().token());
    assertThat(sessions.beginRead(entry)).isTrue();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      java.util.concurrent.Future<?> shutdown = pool.submit(sessions::shutdown);
      while (!entry.shutdownRequested) Thread.yield();
      verify(cursor0, never()).close();
      verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_CANCELLED"), anyString(), anyString());
      sessions.endRead(entry);
      shutdown.get(5, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    InOrder order = inOrder(cursor0, lease0, cursor1, lease1, auditService);
    order.verify(cursor0).close();
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    assertThatThrownBy(() -> sessions.resolve(page.continuation().token()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
  }

  @Test void shutdownCompletesWhenSweeperOwnsCasDuringClose() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));
    MultiTargetReadResult page = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());

    ExecutorService pool = Executors.newSingleThreadExecutor();
    CountDownLatch shutdownStarted = new CountDownLatch(1);
    CountDownLatch releaseClose = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>> shutdown =
        new java.util.concurrent.atomic.AtomicReference<>();
    doAnswer(invocation -> {
      shutdown.set(pool.submit(() -> {
        shutdownStarted.countDown();
        sessions.shutdown();
      }));
      assertThat(shutdownStarted.await(5, TimeUnit.SECONDS)).isTrue();
      releaseClose.countDown();
      return null;
    }).when(cursor0).close();

    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      sessions.sweep();
      shutdown.get().get(5, TimeUnit.SECONDS);
    } finally {
      releaseClose.countDown();
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
      pool.shutdownNow();
    }

    InOrder order = inOrder(cursor0, lease0, cursor1, lease1, auditService);
    order.verify(cursor0).close();
    order.verify(lease0).close();
    order.verify(cursor1).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    assertThatThrownBy(() -> sessions.resolve(page.continuation().token()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.CONTINUATION_INVALID.code());
  }

  @Test void oneSlotDoubleCloseFailureKeepsPrimaryAndSuppressedFailure() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
    QueryCursor cursor1 = cursorOf(session1, row(1, 3, 13));
    MultiTargetReadResult page = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    IllegalStateException cursorFailure = new IllegalStateException("cursor-close");
    IllegalStateException leaseFailure = new IllegalStateException("lease-close");
    doThrow(cursorFailure).when(cursor0).close();
    doThrow(leaseFailure).when(lease0).close();
    MultiTargetPreviewSessions.idleTtl = Duration.ZERO;
    try {
      assertThatThrownBy(sessions::sweep).isSameAs(cursorFailure)
          .satisfies(error -> assertThat(error.getSuppressed()).containsExactly(leaseFailure));
    } finally {
      MultiTargetPreviewSessions.idleTtl = Duration.ofMinutes(10);
    }
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_CANCELLED"), eq("7"), anyString());
    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
  }

  @Test void eofCloseFailureIsAUniqueSourceFailedTerminal() throws Exception {
    MultiTargetReadRequest request = unorderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, null, 11));
    QueryCursor cursor1 = cursorOf(session1);
    IllegalStateException closeFailure = new IllegalStateException("eof-close");
    doThrow(closeFailure).when(cursor0).close();
    assertThatThrownBy(() -> runner.open(request, Duration.ofSeconds(30), new AtomicBoolean()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).reason()).isEqualTo(Code.SOURCE_FAILED);
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_PREVIEW_FINISHED"), anyString(), anyString());
    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
  }

  @ParameterizedTest
  @CsvSource({"OPEN_FAILED, false, SOURCE_FAILED, 1", "DISPATCH_FAILED, true, SOURCE_FAILED, 2",
      "SCHEMA_DRIFT, true, SCHEMA_DRIFT, 2"})
  void secondTargetOpenFailureClosesThePageAndPreservesAuditFacts(
      VerifiedCursorException.Reason reason, boolean dispatched, Code code, int rowQueries) throws Exception {
    MultiTargetReadRequest request = unorderedRequest(1);
    wire(request);
    QueryCursor firstCursor = cursorOf(session0, keyRow(0, 11), keyRow(0, 12));
    VerifiedCursorException failure = new VerifiedCursorException(reason, dispatched);
    when(session1.openVerifiedCursor(any(), any(), any(), any())).thenThrow(failure);
    MultiTargetReadResult first = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(ids(first)).containsExactly(11);
    var pointer = first.continuation();

    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, pointer.token(), pointer.nextPage()))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(code);
          assertThat(rejection.failedOrdinal()).isEqualTo(1);
          assertThat(rejection.getCause()).isSameAs(failure);
        });
    assertThatThrownBy(() -> runner.nextPage(DATASET_ID, pointer.token(), pointer.nextPage()))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CONTINUATION_INVALID));
    assertThat(pageRecords()).hasSize(1);
    ArgumentCaptor<String> terminal = ArgumentCaptor.forClass(String.class);
    InOrder order = inOrder(firstCursor, lease0, lease1, auditService);
    order.verify(firstCursor).close();
    order.verify(lease0).close();
    order.verify(lease1).close();
    order.verify(auditService).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), terminal.capture());
    assertThat(terminal.getValue()).contains("failedOrdinal=1,code=" + code.code(), "scannedRows=2",
        "fields=2,uniqueness=0,leaseAttempts=2,dispatches=" + rowQueries + ",rowQueries=" + rowQueries);
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_PREVIEW_FINISHED"), anyString(), anyString());
  }

  @Test void guardRefusalKeepsItsPlanScopeAndMostRecentDispatchFact() throws Exception {
    MultiTargetReadRequest request = unorderedRequest(1);
    wire(request);
    var refusal = MultiTargetRejection.of(Code.TIMEOUT, "mtp-c1", 2, MultiTargetRejection.NO_TARGET_ORDINAL);
    refusal.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false));
    refusal.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.DISPATCH_FAILED, true));
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenThrow(refusal);

    assertThatThrownBy(() -> runner.open(request, Duration.ofSeconds(30), new AtomicBoolean()))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.TIMEOUT);
          assertThat(rejection.failedOrdinal()).isEqualTo(MultiTargetRejection.NO_TARGET_ORDINAL);
        });
    ArgumentCaptor<String> terminal = ArgumentCaptor.forClass(String.class);
    verify(auditService).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), terminal.capture());
    assertThat(terminal.getValue()).contains("failedOrdinal=-1,code=MULTI_TARGET_TIMEOUT", "leaseAttempts=1,dispatches=1,rowQueries=1");
    verify(lease0, times(1)).close();
    verify(connections, never()).lease(CONNECTION_1);
  }

  @Test void finalDependencyFailureClosesResourcesAndRemovesContinuation() throws Exception {
    MultiTargetReadRequest request = unorderedRequest(1);
    wire(request);
    QueryCursor cursor0 = cursorOf(session0, row(0, null, 11));
    QueryCursor cursor1 = cursorOf(session1);
    MultiTargetRejection rebind = MultiTargetRejection.of(Code.REBINDED, "mtp-c1", 2, 0);
    when(routing.resolve(DATASET_ID, CONTEXT_0)).thenReturn(resolved(0)).thenThrow(rebind);
    assertThatThrownBy(() -> runner.open(request, Duration.ofSeconds(30), new AtomicBoolean()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).reason()).isEqualTo(Code.REBINDED);
    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_PREVIEW_FINISHED"), anyString(), anyString());
  }

  @Test void noneOrderedRawBudgetAtExactBoundaryIsBudgetFailureWithoutFalseFinish() throws Exception {
    MultiTargetReadRequest request = orderedRequest(MultiTargetContract.MAX_LIMIT);
    wire(request);
    cursorOf(session0, rows(0, MultiTargetReadBudget.RAW_ROWS));
    cursorOf(session1);
    assertThatThrownBy(() -> runner.open(request, Duration.ofSeconds(30), new AtomicBoolean()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).reason()).isEqualTo(Code.BUDGET);
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_PREVIEW_FINISHED"), anyString(), anyString());
  }

  @Test void noneUnorderedRawBudgetAtExactBoundaryIsBudgetFailureWithoutFalseFinish() throws Exception {
    MultiTargetReadRequest request = unorderedRequest(MultiTargetContract.MAX_LIMIT);
    wire(request);
    cursorOf(session0, rows(0, MultiTargetReadBudget.RAW_ROWS));
    assertThatThrownBy(() -> runner.open(request, Duration.ofSeconds(30), new AtomicBoolean()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).reason()).isEqualTo(Code.BUDGET);
    verify(auditService, times(1)).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), anyString());
    verify(auditService, never()).record(anyString(), eq("MULTI_TARGET_PREVIEW_FINISHED"), anyString(), anyString());
  }

  // ------------------------------------------------------------------ R2 session capacity (H05-CONTINUATION-CAPACITY-RACE-01)

  @Test void sequentialOpensFillTheTableToTheCapAndTheNextOpenIsStablyRefused() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    wire(request);
    List<String> tokens = new ArrayList<>();
    for (int i = 0; i < MultiTargetPreviewSessions.MAX_SESSIONS; i++) {
      cursorOf(session0, row(0, 1, 11), row(0, 2, 12));
      cursorOf(session1, row(1, 3, 13));
      MultiTargetReadResult page1 = runner.open(request, Duration.ofSeconds(30), new AtomicBoolean());
      assertThat(page1.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_PAGE);
      tokens.add(page1.continuation().token());
    }
    // Every filled slot stays individually resolvable and continuable.
    for (String token : tokens) assertThat(sessions.resolve(token)).isNotNull();

    // The open past the cap is the stable 400 request-shape refusal and left no lease or row query behind.
    assertThatThrownBy(() -> runner.open(request, Duration.ofSeconds(30), new AtomicBoolean()))
        .isInstanceOf(MultiTargetRejection.class)
        .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.REQUEST_INVALID.code());
    verify(connections, times(2 * MultiTargetPreviewSessions.MAX_SESSIONS)).lease(anyLong());
    // The refusal removed nothing: a live pointer still resolves.
    assertThat(sessions.resolve(tokens.get(0))).isNotNull();
  }

  @Test void concurrentOpensAtTheCapacityBoundaryNeverExceedTheSessionCap() throws Exception {
    MultiTargetReadRequest request = orderedRequest(1);
    MultiTargetPlan.Plan plan = plan(request);
    List<MultiTargetDescribeResult.TargetEvidence> evidence =
        List.of(evidence(0, true), evidence(1, true));
    List<MultiTargetFieldSets.TargetFieldSets> sets = List.of(orderedSets(0), orderedSets(1));
    Map<String, FieldPolicyService.Decision> decisions = Map.of();
    int threads = 4 * MultiTargetPreviewSessions.MAX_SESSIONS;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<java.util.concurrent.Future<MultiTargetPreviewSessions.Entry>> opens = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        opens.add(pool.submit(() -> {
          start.await();
          MultiTargetDescribeBudget shared = new MultiTargetDescribeBudget(Duration.ofSeconds(30),
              MultiTargetReadRunner.RAW_BYTE_POOL, new AtomicBoolean());
          MultiTargetReadBudget budget = new MultiTargetReadBudget(shared, 1);
          MultiTargetPageExecutor.SessionRead read =
              new MultiTargetPageExecutor.SessionRead(plan, sets, evidence, budget, null);
          return sessions.create(plan, request, evidence, sets, decisions, budget, null, null, 2, 0,
              List.of("player_id", "__gm_target"), read);
        }));
      }
      start.countDown();

      List<MultiTargetPreviewSessions.Entry> live = new ArrayList<>();
      int refused = 0;
      for (java.util.concurrent.Future<MultiTargetPreviewSessions.Entry> open : opens) {
        try {
          live.add(open.get(30, TimeUnit.SECONDS));
        } catch (ExecutionException failure) {
          assertThat(failure.getCause()).isInstanceOf(MultiTargetRejection.class);
          assertThat(((MultiTargetRejection) failure.getCause()).code()).isEqualTo(Code.REQUEST_INVALID.code());
          refused++;
        }
      }
      // The atomic reservation admits exactly the cap, never one more, whatever the interleaving.
      assertThat(live).hasSize(MultiTargetPreviewSessions.MAX_SESSIONS);
      assertThat(refused).isEqualTo(threads - MultiTargetPreviewSessions.MAX_SESSIONS);
      for (MultiTargetPreviewSessions.Entry entry : live) {
        assertThat(sessions.resolve(entry.token)).isSameAs(entry);
      }
      // No unit leaked past the cap: a further open is refused too.
      assertThatThrownBy(() -> sessions.create(plan, request, evidence, sets, decisions,
          new MultiTargetReadBudget(new MultiTargetDescribeBudget(Duration.ofSeconds(30),
              MultiTargetReadRunner.RAW_BYTE_POOL, new AtomicBoolean()), 1), null, null, 2, 0,
          List.of("player_id", "__gm_target"), new MultiTargetPageExecutor.SessionRead(plan, sets, evidence,
              new MultiTargetReadBudget(new MultiTargetDescribeBudget(Duration.ofSeconds(30),
                  MultiTargetReadRunner.RAW_BYTE_POOL, new AtomicBoolean()), 1), null)))
          .isInstanceOf(MultiTargetRejection.class)
          .extracting(e -> ((MultiTargetRejection) e).code()).isEqualTo(Code.REQUEST_INVALID.code());
    } finally {
      pool.shutdownNow();
      assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }
}
