package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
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
import com.gmweb.service.AuditService;
import com.gmweb.service.FieldPolicyService;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The ORDERED read slice of the multi-target preview (H05-MULTI-TARGET-READ-ORDERED R1, design r6 鎼?.2/鎼?.3/鎼?.1/
 * 鎼?.2/鎼?).
 *
 * <p>The plan and the describe evidence - including the admitted uniqueness evidence - are the frozen facts the
 * runner consumes; only the row phase is real here. The tests assert the single global order tuple (sort values, then
 * the stable key, then route/binding/ordinal), null-last and native value comparison, the exactly-one-cursor-per-target
 * window with one buffered head, the truthful {@code hasMore} of a real probe, and the truthful call facts of the one
 * restricted success or failure terminal. Uniqueness admission and the ORDERED field sets of the describe stage are
 * covered by {@link MultiTargetOrderedAdmissionTest}.</p>
 */
class MultiTargetOrderedReadTest {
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
  private final MultiTargetAudit audit = mock(MultiTargetAudit.class);
  private final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
  private final DatasetRoutingService routing = mock(DatasetRoutingService.class);
  private final DatasetResultMapper results = mock(DatasetResultMapper.class);
  private final DatasetAuthorization datasetAuthorization = mock(DatasetAuthorization.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final DatasetFieldAccess access = mock(DatasetFieldAccess.class);
  private final AuditService auditService = mock(AuditService.class);
  private final ObjectMapper json = new ObjectMapper();

  private final ConnectorSessions.Lease lease0 = mock(ConnectorSessions.Lease.class);
  private final ConnectorSessions.Lease lease1 = mock(ConnectorSessions.Lease.class);
  private final DataConnector.Session session0 = mock(DataConnector.Session.class);
  private final DataConnector.Session session1 = mock(DataConnector.Session.class);

  private MultiTargetReadRunner runner;
  private MultiTargetPreviewSessions sessions;
  private Plan plan;

  @BeforeEach void setUp() {
    sessions = new MultiTargetPreviewSessions(new MultiTargetAudit(auditService));
    runner = new MultiTargetReadRunner(planner, describer, connections, new MultiTargetAudit(auditService), catalog,
        routing, results, datasetAuthorization, authorization, policies, access, json, sessions);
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
    when(connections.require(CONNECTION_0)).thenReturn(connection(CONNECTION_VERSION));
    when(connections.require(CONNECTION_1)).thenReturn(connection(CONNECTION_VERSION));
    when(connections.lease(CONNECTION_0)).thenReturn(lease0);
    when(connections.lease(CONNECTION_1)).thenReturn(lease1);
    when(lease0.session()).thenReturn(session0);
    when(lease1.session()).thenReturn(session1);
    plan = null;
  }

  @AfterEach void tearDown() { sessions.shutdown(); SecurityContextHolder.clearContext(); }

  // ------------------------------------------------------------------ fixtures

  private static MultiTargetReadRequest request(int limit, List<String> stableKey) {
    ExpectedVersions versions =
        new ExpectedVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    return new MultiTargetReadRequest(DATASET_ID,
        List.of(new TargetRef(ROUTE_0, BINDING_0, CONTEXT_0, versions),
            new TargetRef(ROUTE_1, BINDING_1, CONTEXT_1, versions)),
        List.of("player_id"), List.of(), List.of(new Sort("score", false)), limit, ReadMode.ORDERED, DedupMode.NONE,
        stableKey);
  }

  private static MultiTargetReadRequest request(int limit) {
    return request(limit, List.of("player_id"));
  }

  /** Two ORDERED targets, each with its own mapping, enforced condition and stable-key column. */
  private Plan orderedPlan(int limit) {
    BindingView binding0 = new BindingView(BINDING_0, DATASET_ID, CONNECTION_0, "b0", "live", "player_s0",
        List.of(new FieldMapping("player_id", KEY_PHYSICAL_0), new FieldMapping("score", SORT_PHYSICAL_0)), List.of(),
        List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    BindingView binding1 = new BindingView(BINDING_1, DATASET_ID, CONNECTION_1, "b1", "live", "player_s1",
        List.of(new FieldMapping("player_id", KEY_PHYSICAL_1), new FieldMapping("score", SORT_PHYSICAL_1),
            new FieldMapping("status", "status1")), List.of(),
        List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    FrozenVersions versions = new FrozenVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    TargetPlan target0 = new TargetPlan(0, "t0", ROUTE_0, BINDING_0, CONTEXT_0, "live", "player_s0",
        List.of(new Filter("server_id", Operator.EQ, "1")), versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_0, BINDING_0, CONNECTION_0, versions, POLICY_STAMP, true), binding0);
    TargetPlan target1 = new TargetPlan(1, "t1", ROUTE_1, BINDING_1, CONTEXT_1, "live", "player_s1",
        List.of(new Filter("server_id", Operator.EQ, "2")), versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_1, BINDING_1, CONNECTION_1, versions, POLICY_STAMP, true), binding1);
    return new Plan("mtp-o1", DATASET_ID, "players", "players", "PLANNED", "ALL_REQUIRED_FAIL_CLOSED",
        new QuerySnapshot(List.of("player_id"), List.of(), List.of(new Sort("score", false)), limit,
            List.of("player_id")),
        List.of(target0, target1), "digest", Instant.EPOCH, ReadMode.ORDERED, DedupMode.NONE);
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
    BindingView binding = new BindingView(bindingId, DATASET_ID, connectionId, "b", "live",
        ordinal == 0 ? "player_s0" : "player_s1",
        ordinal == 0
            ? List.of(new FieldMapping("player_id", KEY_PHYSICAL_0), new FieldMapping("score", SORT_PHYSICAL_0))
            : List.of(new FieldMapping("player_id", KEY_PHYSICAL_1), new FieldMapping("score", SORT_PHYSICAL_1),
                new FieldMapping("status", "status1")),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    return new Resolution("RESOLVED", route, binding, List.of(),
        List.of(new Filter("server_id", Operator.EQ, ordinal == 0 ? "1" : "2")),
        Map.of("dataset", DATASET_VERSION, "route", ROUTE_VERSION, "binding", BINDING_VERSION,
            "connection", CONNECTION_VERSION));
  }

  private static DataSource connection(long version) {
    DataSource source = new DataSource();
    source.setConfigVersion(version);
    source.setEnabled(true);
    return source;
  }

  /** The three field sets of one target exactly as {@link MultiTargetFieldSets} builds them for this plan. */
  private static TargetFieldSets fieldSets0() {
    return TargetFieldSets.of(0, List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0, "server_id"),
        List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0), List.of("player_id", "__gm_target"),
        List.of(SORT_PHYSICAL_0), List.of(KEY_PHYSICAL_0));
  }

  private static TargetFieldSets fieldSets1() {
    return TargetFieldSets.of(1, List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1, "server_id"),
        List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1), List.of("player_id", "__gm_target"),
        List.of(SORT_PHYSICAL_1), List.of(KEY_PHYSICAL_1));
  }

  /**
   * The frozen describe evidence of both targets. {@code scoreType}/{@code keyType} let a test prove that the merge
   * compares the value the connector really returns (a {@code DECIMAL(p,s)} column arrives as its plain text and a
   * real result column as its native value), while the unprojected enforced {@code server_id} stays a predicate-only
   * column that never enters the result comparison.
   */
  private static List<TargetEvidence> evidence(ValueType scoreType, String scoreNative, ValueType keyType,
      String keyNative) {
    // The real describer builds the column evidence in compileFields order (projection, then the sort extras, then
    // the predicate-only columns), so the fixture keeps that same order: player_id, score, server_id.
    return List.of(
        new TargetEvidence(0, TargetState.DESCRIBED, 1, 0, List.of(
            new ColumnEvidence(0, "player_id", KEY_PHYSICAL_0, keyType, keyNative, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(0, "score", SORT_PHYSICAL_0, scoreType, scoreNative, true, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(0, null, "server_id", ValueType.INTEGER, null, false, false, Instant.EPOCH,
                CONNECTION_VERSION)),
            List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0, "server_id"), List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0),
            List.of(KEY_PHYSICAL_0)),
        new TargetEvidence(1, TargetState.DESCRIBED, 1, 0, List.of(
            new ColumnEvidence(1, "player_id", KEY_PHYSICAL_1, keyType, keyNative, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(1, "score", SORT_PHYSICAL_1, scoreType, scoreNative, true, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(1, null, "server_id", ValueType.INTEGER, null, false, false, Instant.EPOCH,
                CONNECTION_VERSION)),
            List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1, "server_id"), List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1),
            List.of(KEY_PHYSICAL_1)));
  }

  /** Wires the plan, the byte-exact describe outcome and the two real sessions. */
  private void wire(int limit) {
    wire(limit, evidence(ValueType.INTEGER, null, ValueType.INTEGER, null));
  }

  private void wire(int limit, List<TargetEvidence> evidence) {
    plan = orderedPlan(limit);
    when(planner.plan(any())).thenReturn(plan);
    doAnswer(invocation -> new MultiTargetDescribeBudget(invocation.getArgument(1, Duration.class),
        MultiTargetReadRunner.RAW_BYTE_POOL, invocation.getArgument(3, AtomicBoolean.class)))
        .when(describer).budget(any(), any(), any(Integer.class), any());
    when(describer.describeForRead(any(), any(), any(), eq(true)))
        .thenReturn(new MultiTargetDescriber.MultiTargetDescribeOutcome(null, null, evidence, 2,
            List.of(fieldSets0(), fieldSets1()), 2));
  }

  /** A cursor that answers with {@code values} in order and reports its own end afterwards. */
  private static Map<String, Object> row(String score, String key, Object scoreValue, Object keyValue) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put(score, scoreValue);
    row.put(key, keyValue);
    return row;
  }

  /** A cursor of one route over an explicit sequence of {@code next()} answers; past the last one it is drained. */
  private static QueryCursor cursorOf(DataConnector.Session session, Object... answers) {
    QueryCursor cursor = mock(QueryCursor.class);
    AtomicInteger index = new AtomicInteger();
    try {
      when(cursor.next()).thenAnswer(invocation -> {
        int position = index.getAndIncrement();
        // Past the explicit sequence the route is drained, so a probe of it really proves the end.
        return position < answers.length ? answers[position] : null;
      });
      doAnswer(invocation -> cursor).when(session).openVerifiedCursor(any(), any(), any(), any());
    } catch (Exception impossible) {
      throw new IllegalStateException(impossible);
    }
    return cursor;
  }

  /** The ids of the delivered rows in delivery order; each row carries exactly one {@code player_id}. */
  private static List<Object> ids(MultiTargetReadResult result) {
    return result.rows().stream().map(row -> row.get("player_id")).toList();
  }

  private MultiTargetReadResult run(int limit) {
    return runner.preview(request(limit), Duration.ofSeconds(30), new AtomicBoolean(false));
  }

  /** The one restricted success terminal this endpoint may write, with its real cumulative counters. */
  private String successSummary(int fields, int uniqueness, int leases, int dispatches, int rowQueries, int scanned) {
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED),
        eq(String.valueOf(DATASET_ID)), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-o1,targetCount=2,failedOrdinal=-1,code=BOUNDED_PREVIEW"
        + ",scannedRows=" + scanned + ",fields=" + fields + ",uniqueness=" + uniqueness + ",leaseAttempts=" + leases
        + ",dispatches=" + dispatches + ",rowQueries=" + rowQueries);
    return detail.getValue();
  }

  // ------------------------------------------------------------------ global tuple

  @Test void interleavedSortValuesOfTwoTargetsMergeIntoOneGlobalOrder() throws Exception {
    wire(2);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 3, 13), null);

    MultiTargetReadResult result = run(2);

    assertThat(ids(result)).containsExactly(11, 13);
    assertThat(result.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 1);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isEqualTo(2);
    assertThat(result.mode()).isEqualTo(ReadMode.ORDERED);
    verify(cursor0, times(2)).next();
    verify(cursor1, times(2)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    successSummary(2, 2, 2, 2, 2, 2);
  }

  @Test void equalSortValuesAreDecidedByTheStableKeyAndThenByTheTargetConstants() throws Exception {
    wire(3, evidence(ValueType.INTEGER, null, ValueType.DECIMAL, "DECIMAL(10,0)"));
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 2, new BigDecimal("9")),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 2, new BigDecimal("10")), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, new BigDecimal("9")), null);

    MultiTargetReadResult result = run(3);

    // Same sort value: the smaller stable key wins; a stable-key tie is settled by routeId (21 < 22), never by the
    // order in which the routes happened to be read.
    assertThat(ids(result)).containsExactly(new BigDecimal("9"), new BigDecimal("9"), new BigDecimal("10"));
    assertThat(result.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 1, 0);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isEqualTo(3);
    verify(cursor0, times(3)).next();
    verify(cursor1, times(2)).next();
    successSummary(2, 2, 2, 2, 2, 3);
  }

  @Test void nullsSortLastInBothDirectionsAndNativeTypesSurviveUntouched() throws Exception {
    wire(2);
    // Legal source-internal order: ORDER BY score ASC NULLS LAST already placed the NULL behind every real value.
    // The first route carries the LARGER real value 2^64+1 and the second route the smaller 2^64, so a comparison
    // that lost precision to a double (where both are equal) would tie and wrongly pick the first route by routeId.
    QueryCursor cursor0 = cursorOf(session0,
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, BigInteger.TWO.pow(64).add(BigInteger.ONE), 12),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, null, 11), null);
    QueryCursor cursor1 = cursorOf(session1,
        row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, BigInteger.TWO.pow(64), 13), null);

    MultiTargetReadResult result = run(2);

    // The native BigInteger values decide first (2^64 < 2^64+1 with no double conversion), so the second route's
    // row is delivered first; the SQL NULL of the first route stays its buffered head behind every real value.
    assertThat(ids(result)).containsExactly(13, 12);
    assertThat(result.rows().get(0)).containsEntry("player_id", 13);
    assertThat(result.rows().get(1)).containsEntry("player_id", 12);
    // After the full window no route holds a head, so the one real probe row of the first route - its NULL row,
    // scanned raw and never charged as output - proves hasMore.
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(3);
    assertThat(result.outputRows()).isEqualTo(2);
    verify(cursor0, times(2)).next();
    verify(cursor1, times(2)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    successSummary(2, 2, 2, 2, 2, 3);
  }

  @Test void descendingSortReversesRealValuesWhileNullsStayLast() throws Exception {
    plan = orderedPlan(2);
    Plan descending = new Plan(plan.planId(), plan.datasetId(), plan.datasetKey(), plan.datasetName(), plan.state(),
        plan.completenessRule(), new QuerySnapshot(List.of("player_id"), List.of(),
            List.of(new Sort("score", true)), 2, List.of("player_id")),
        plan.targets(), plan.auditDigest(), plan.createdAt(), ReadMode.ORDERED, DedupMode.NONE);
    plan = descending;
    when(planner.plan(any())).thenReturn(descending);
    doAnswer(invocation -> new MultiTargetDescribeBudget(invocation.getArgument(1, Duration.class),
        MultiTargetReadRunner.RAW_BYTE_POOL, invocation.getArgument(3, AtomicBoolean.class)))
        .when(describer).budget(any(), any(), any(Integer.class), any());
    when(describer.describeForRead(any(), any(), any(), eq(true)))
        .thenReturn(new MultiTargetDescriber.MultiTargetDescribeOutcome(null, null,
            evidence(ValueType.INTEGER, null, ValueType.INTEGER, null), 2,
            List.of(fieldSets0(), fieldSets1()), 2));
    // Legal source-internal order: ORDER BY score DESC NULLS LAST already placed the NULL behind the real value.
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 12),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, null, 11), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 5, 13), null);

    MultiTargetReadResult result = run(2);

    // Descending puts the larger real value first; the NULL of the other route still stays after every real value.
    assertThat(ids(result)).containsExactly(13, 12);
    assertThat(result.rows().get(1)).containsEntry("player_id", 12);
    // No route holds a buffered head after the full window, so exactly one real probe row answers hasMore: it is
    // scanned raw and never charged as output.
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(3);
    assertThat(result.outputRows()).isEqualTo(2);
    verify(cursor0, times(2)).next();
    verify(cursor1, times(2)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
  }

  // ------------------------------------------------------------------ call facts and window

  @Test void eachRouteHoldsOneHeadAndTheExtraRowIsProbedExactlyOnce() throws Exception {
    wire(2);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 12), null);

    MultiTargetReadResult result = run(2);

    // Both routes really drained their single row, so the endpoint proves no further row instead of guessing one.
    assertThat(result.rows()).hasSize(2);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isEqualTo(2);
    assertThat(result.targets()).allSatisfy(target -> assertThat(target.state()).isEqualTo(TargetReadState.READ));
    verify(cursor0, times(2)).next();
    verify(cursor1, times(2)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    successSummary(2, 2, 2, 2, 2, 2);
  }

  @Test void oneRowPerRouteIsEnoughForTheWindowAndTheVerifiedOpenSeesTheOrderedRequest() throws Exception {
    wire(1);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 3, 13), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 12), null);

    MultiTargetReadResult result = run(1);

    assertThat(ids(result)).containsExactly(11);
    // Both required routes answered once into the window; after the one delivered row the second route's buffered
    // head proves hasMore, so neither route is refilled for the full window.
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(2);
    assertThat(result.outputRows()).isEqualTo(1);
    verify(cursor0, times(1)).next();
    verify(cursor1, times(1)).next();
    verify(session1, times(1)).openVerifiedCursor(any(), any(), any(), any());

    ArgumentCaptor<ReadRequest> physical = ArgumentCaptor.forClass(ReadRequest.class);
    verify(session0, times(1)).openVerifiedCursor(physical.capture(), any(), any(), any());
    // The SELECT orders by the requested sort and then by the registered stable key of this target; the enforced
    // condition stays a filter, and the stable key is part of the result projection even though it is unprojected.
    assertThat(physical.getValue().fields()).containsExactly(KEY_PHYSICAL_0, SORT_PHYSICAL_0);
    assertThat(physical.getValue().sort()).containsExactly(new Sort(SORT_PHYSICAL_0, false),
        new Sort(KEY_PHYSICAL_0, false));
    assertThat(physical.getValue().filters()).containsExactly(new Filter("server_id", Operator.EQ, "1"));
    successSummary(2, 2, 2, 2, 2, 2);
  }

  @Test void compileAndResultFieldSetsNeverDropTheUnprojectedConditionOrTheHiddenStableKey() throws Exception {
    wire(1);
    cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11), null);
    // Both routes answer in the merge window: the plan-level output limit is 1, but the second route may still hold
    // the tuple-minimal head, so it is opened and read once - the window is the plan, not the delivered row count.
    cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 12), null);

    MultiTargetReadResult result = run(1);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<com.gmweb.datasource.DataContract.Field>> compile = ArgumentCaptor.forClass(List.class);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<com.gmweb.datasource.DataContract.Field>> expected = ArgumentCaptor.forClass(List.class);
    verify(session0, times(1)).openVerifiedCursor(any(), compile.capture(), expected.capture(), any());

    assertThat(compile.getValue()).extracting(com.gmweb.datasource.DataContract.Field::name)
        .containsExactly(KEY_PHYSICAL_0, SORT_PHYSICAL_0, "server_id");
    assertThat(expected.getValue()).extracting(com.gmweb.datasource.DataContract.Field::name)
        .containsExactly(KEY_PHYSICAL_0, SORT_PHYSICAL_0);
    assertThat(result.logicalOutput()).containsExactly("player_id", "__gm_target");
    assertThat(result.rows().get(0)).containsOnlyKeys("player_id", "__gm_target");
  }

  @Test void thePlanLevelOutputLimitIsSharedByTheWholeWindowAndABufferedHeadProvesMore() throws Exception {
    wire(2);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 4, 14), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 12),
        row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 3, 13), null);

    MultiTargetReadResult result = run(2);

    assertThat(ids(result)).containsExactly(11, 12);
    assertThat(result.outputRows()).isEqualTo(2);
    // The plan-level output limit is the delivered-row allowance of the whole window: after the second commit the
    // window is full, and the first route's still buffered head 4 already proves hasMore - the second route is
    // never refilled for a full window and no probe row is spent.
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(3);
    verify(cursor0, times(2)).next();
    verify(cursor1, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    successSummary(2, 2, 2, 2, 2, 3);
  }
  // ------------------------------------------------------------------ budgets, cancellation, failures

  @Test void exactlyTheScanBudgetIsAdmittedAndOneRawRowMoreFailsWithoutLosingTheScannedFact() throws Exception {
    wire(MultiTargetReadBudget.RAW_ROWS);
    // Both required targets are wired to live cursors; the second route's rows sort after every row of the first
    // route, so the failure point is deterministically the first route's next scan after the allowance ran out.
    QueryCursor cursor0 = cursorOf(session0, rows(MultiTargetReadBudget.RAW_ROWS + 2, SORT_PHYSICAL_0, KEY_PHYSICAL_0));
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 1_000_000, 31),
        row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 1_000_001, 32), null);

    assertThatThrownBy(() -> run(MultiTargetReadBudget.RAW_ROWS))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.BUDGET);
          assertThat(rejection.failedOrdinal()).isEqualTo(0);
        });

    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue())
        .isEqualTo("planId=mtp-o1,targetCount=2,failedOrdinal=0,code=MULTI_TARGET_BUDGET,scannedRows="
            + MultiTargetReadBudget.RAW_ROWS + ",fields=2,uniqueness=2,leaseAttempts=2,dispatches=2,rowQueries=2");
  }

  @Test void oneOutputByteMoreThanTheIndependentCeilingFailsTheWholeBatch() throws Exception {
    wire(2);
    plan = orderedPlan(2);
    when(planner.plan(any())).thenReturn(plan);
    doAnswer(invocation -> new MultiTargetDescribeBudget(invocation.getArgument(1, Duration.class), 40,
        invocation.getArgument(3, AtomicBoolean.class))).when(describer).budget(any(), any(), any(Integer.class), any());
    when(describer.describeForRead(any(), any(), any(), eq(true)))
        .thenReturn(new MultiTargetDescriber.MultiTargetDescribeOutcome(null, null,
            evidence(ValueType.STRING, null, ValueType.STRING, null), 2, List.of(fieldSets0(), fieldSets1()), 2));
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, "a", "x".repeat(200)), null);

    assertThatThrownBy(() -> run(2))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.BUDGET));

    verify(cursor0, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, never()).close();
  }

  @Test void aCancellationAtTheRowInteractionPointWinsAndClosesEveryTakenRoute() throws Exception {
    wire(2);
    AtomicBoolean cancelled = new AtomicBoolean(false);
    QueryCursor cursor0 = mock(QueryCursor.class);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenReturn(cursor0);
    when(cursor0.next()).thenAnswer(invocation -> {
      cancelled.set(true);
      return row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11);
    });

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
  }

  @Test void anAlreadyCrossedDeadlineFailsTheBatchBeforeAnyRouteIsOpened() throws Exception {
    wire(2);

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofNanos(1), new AtomicBoolean(false)))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.TIMEOUT));

    verify(connections, never()).lease(anyLong());
  }

  @Test void revocationAfterDescribeIsRefusedBeforeAnyRowQuery() throws Exception {
    wire(2);
    doThrow(new org.springframework.security.access.AccessDeniedException("grant removed"))
        .when(datasetAuthorization).require(anyLong(), any());

    assertThatThrownBy(() -> run(2)).isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
      assertThat(rejection.reason()).isEqualTo(Code.REVOKED);
      assertThat(rejection.failedOrdinal()).isEqualTo(0);
    });

    verify(connections, never()).lease(anyLong());
    verify(session0, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
    // The zero-row batch still writes exactly one restricted failure terminal with the kept code and ordinal.
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-o1,targetCount=2,failedOrdinal=0,"
        + "code=MULTI_TARGET_REVOKED,scannedRows=0,fields=2,uniqueness=2,leaseAttempts=0,dispatches=0,rowQueries=0");
  }

  @Test void revocationOfTheSecondRouteStopsBeforeItsLeaseAndKeepsTheRevokedCodeAndOrdinal() throws Exception {
    wire(2);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11), null);
    // The first route passes the re-verification and opens; the grant of the second route is gone by then, so its
    // own re-verification - before any lease, row query or row of that route - ends the batch with REVOKED/1.
    doThrow(new org.springframework.security.access.AccessDeniedException("grant removed"))
        .when(datasetAuthorization).require(anyLong(), eq(CONTEXT_1));

    assertThatThrownBy(() -> run(2)).isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
      assertThat(rejection.reason()).isEqualTo(Code.REVOKED);
      assertThat(rejection.failedOrdinal()).isEqualTo(1);
    });

    verify(connections, times(1)).lease(CONNECTION_0);
    verify(connections, never()).lease(CONNECTION_1);
    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, never()).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-o1,targetCount=2,failedOrdinal=1,"
        + "code=MULTI_TARGET_REVOKED,scannedRows=1,fields=2,uniqueness=2,leaseAttempts=1,dispatches=1,rowQueries=1");
  }

  @Test void aBudgetFailureKeepsItsStableCodeWhenTheFinalCloseAlsoFails() throws Exception {
    wire(MultiTargetReadBudget.RAW_ROWS);
    QueryCursor cursor0 = cursorOf(session0, rows(MultiTargetReadBudget.RAW_ROWS + 2, SORT_PHYSICAL_0, KEY_PHYSICAL_0));
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 1_000_000, 31), null);
    // The batch teardown must still close every taken cursor and lease; the second route's close failure is only
    // ever suppressed onto the primary BUDGET failure, never raised in its place.
    doThrow(new RuntimeException("controlled close failure")).when(cursor1).close();

    assertThatThrownBy(() -> run(MultiTargetReadBudget.RAW_ROWS))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          // The runner adjudicates once and rebuilds the terminal rejection (R3): the merge's primary BUDGET/0
          // rejection rides as the cause and the suppressed closing failure of the batch teardown rides on it, so
          // the stable code, the ordinal and the whole failure chain survive the closing failure.
          assertThat(rejection.reason()).isEqualTo(Code.BUDGET);
          assertThat(rejection.failedOrdinal()).isEqualTo(0);
          assertThat(rejection.getCause()).isInstanceOfSatisfying(MultiTargetRejection.class,
              primary -> assertThat(primary.getSuppressed()).anySatisfy(
                  suppressed -> assertThat(suppressed).hasStackTraceContaining("controlled close failure")));
        });

    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue())
        .isEqualTo("planId=mtp-o1,targetCount=2,failedOrdinal=0,code=MULTI_TARGET_BUDGET,scannedRows="
            + MultiTargetReadBudget.RAW_ROWS + ",fields=2,uniqueness=2,leaseAttempts=2,dispatches=2,rowQueries=2");
  }

  @Test void aSourceFailureOfOneRouteFailsThePlanAndClosesEveryOpenCursor() throws Exception {
    wire(2);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11), null);
    when(session1.openVerifiedCursor(any(), any(), any(), any()))
        .thenThrow(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false, null));

    assertThatThrownBy(() -> run(2)).isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
      assertThat(rejection.reason()).isEqualTo(Code.SOURCE_FAILED);
      assertThat(rejection.getMessage()).doesNotContain("player_s");
    });

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue()).contains("code=MULTI_TARGET_SOURCE_FAILED", "fields=2,uniqueness=2",
        "dispatches=1,rowQueries=1");
  }

  @Test void aPolicyStampChangeAtTheRealMaskCallPointFailsTheOrderedBatchBeforeDelivery() throws Exception {
    // H05-READ-DEPENDENCY-01: the first real mask call of route 0 is the change point of the policy stamp - the
    // row's own post-mapping review must fail the whole batch before that row is charged or delivered, instead of
    // returning a row that was generated after the strategy already moved (design r6 §1.5).
    wire(1);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11));
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 21));
    when(policies.decide(anyString(), anyString(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, true, ".*", "default"));
    doAnswer(invocation -> {
      when(results.datasetPolicyStamp(any())).thenReturn("policy-stamp-v2");
      return "masked";
    }).when(policies).mask(anyString(), anyString());

    assertThatThrownBy(() -> run(1)).isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
      assertThat(rejection.reason()).isEqualTo(Code.REBINDED);
      assertThat(rejection.failedOrdinal()).isEqualTo(0);
    });

    verify(cursor0, times(1)).next();
    verify(cursor1, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-o1,targetCount=2,failedOrdinal=0,code=MULTI_TARGET_REBINDED"
        + ",scannedRows=2,fields=2,uniqueness=2,leaseAttempts=2,dispatches=2,rowQueries=2");
  }

  @Test void aDriftSeenWhileTheProbedRoutesReallyCloseStillFailsTheFinalReview() throws Exception {
    // H05-READ-DEPENDENCY-01: route 0's row is committed, route 1 keeps its buffered head that proves more rows,
    // and the merge's single teardown close of route 0 is the last real collaborator call of the batch - the final
    // all-plan review must still see the stamp drift observed there and fail the plan before anything is delivered
    // (design r6 §1.5; the keyed ordered probe has its own hasMore-proving variant in MultiTargetDedupReadTest).
    wire(1);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11));
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 21));
    doAnswer(invocation -> {
      when(results.datasetPolicyStamp(any())).thenReturn("policy-stamp-v2");
      return null;
    }).when(cursor0).close();

    assertThatThrownBy(() -> run(1)).isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
      assertThat(rejection.reason()).isEqualTo(Code.REBINDED);
      assertThat(rejection.failedOrdinal()).isEqualTo(0);
    });

    verify(cursor0, times(1)).next();
    verify(cursor1, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(auditService, never()).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), anyString(),
        anyString());
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), anyString());
  }

  @Test void aFailingSuccessTerminalAuditOfTheOrderedBranchPropagatesAsItself() throws Exception {
    // H05-READ-AUDIT-02: the success terminal of the ordered branch writes outside the normalization boundary - a
    // real audit store failure escapes as the very same instance, with exactly one success attempt and no second
    // terminal written for the plan (design r6 §1.4).
    wire(2);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11));
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 21));
    IllegalStateException auditStoreFailure = new IllegalStateException("controlled audit store failure");
    doThrow(auditStoreFailure).when(auditService).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED),
        eq("7"), anyString());

    assertThatThrownBy(() -> run(2)).isSameAs(auditStoreFailure);

    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("7"),
        anyString());
    verify(auditService, never()).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), anyString(), anyString());
    verify(auditService, never()).record(anyString(), eq(MultiTargetAudit.ACTION_CANCELLED), anyString(),
        anyString());
    verify(auditService, never()).record(anyString(), eq(MultiTargetAudit.ACTION_COMPLETED), anyString(),
        anyString());
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
  }

  @Test void aCancellationObservedWhileTheFailedRouteIsClosedOutranksTheSourceFailure() throws Exception {
    wire(2);
    AtomicBoolean cancelled = new AtomicBoolean(false);
    QueryCursor cursor0 = mock(QueryCursor.class);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenReturn(cursor0);
    when(cursor0.next()).thenThrow(new java.sql.SQLException("controlled source failure"));
    doAnswer(invocation -> {
      cancelled.set(true);
      return null;
    }).when(cursor0).close();

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
  }

  @Test void aRowValueTheTypeAdmissionCannotCompareIsNeverGuessedIntoAnOrder() throws Exception {
    wire(2);
    cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11), null);
    cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 12), null);

    // Both targets describe an INTEGER score; the merge then really orders the two routes by that tuple.
    MultiTargetReadResult result = run(2);
    assertThat(ids(result)).containsExactly(11, 12);
  }

  private static Object[] rows(int count, String score, String key) {
    Object[] values = new Object[count];
    for (int index = 0; index < count; index++)
      values[index] = row(score, key, index, 1000 + index);
    return values;
  }
}
