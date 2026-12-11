package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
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
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetDescriber.MultiTargetDescribeOutcome;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetState;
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
import com.gmweb.service.FieldPolicyService;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Failure-shaped tests of the bounded single-shot execution preview (H05-MULTI-TARGET-READ-EXECUTION R2, design r6
 * §1.3/§1.5/§3.1/§4). The plan and the describe evidence are the frozen facts of the accepted slices; only the row
 * phase is real here. Every test asserts the truthful call counters, the single terminal audit and the restricted
 * preview semantics: never exportable, never a completion claim, the caller's limit is a plan-level batch limit and
 * the scan budget is independent of it.
 */
class MultiTargetReadRunnerTest {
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
  private final ObjectMapper json = new ObjectMapper();

  private final ConnectorSessions.Lease lease0 = mock(ConnectorSessions.Lease.class);
  private final ConnectorSessions.Lease lease1 = mock(ConnectorSessions.Lease.class);
  private final DataConnector.Session session0 = mock(DataConnector.Session.class);
  private final DataConnector.Session session1 = mock(DataConnector.Session.class);

  private MultiTargetReadRunner runner;
  private MultiTargetPreviewSessions sessions;
  /** The frozen plan the current test wired; the caller's plan-level output limit is re-frozen from the test's. */
  private Plan wired;

  @BeforeEach void setUp() {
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
  }

  @AfterEach void tearDown() { sessions.shutdown(); SecurityContextHolder.clearContext(); }

  /** Two targets over the same dataset in two explicit contexts; the frozen facts of the accepted slices. */
  private static Plan twoTargetPlan() {
    BindingView binding0 = new BindingView(BINDING_0, DATASET_ID, CONNECTION_0, "b0", "live", "player_s0",
        List.of(new FieldMapping("player_id", "pid0")), List.of(), List.of(), Distribution.DEDICATED_OBJECT,
        true, BINDING_VERSION, null, null, null);
    BindingView binding1 = new BindingView(BINDING_1, DATASET_ID, CONNECTION_1, "b1", "live", "player_s1",
        List.of(new FieldMapping("player_id", "pid1")), List.of(), List.of(), Distribution.DEDICATED_OBJECT,
        true, BINDING_VERSION, null, null, null);
    FrozenVersions versions = new FrozenVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    Dependency dependency0 = new Dependency(ROUTE_0, BINDING_0, CONNECTION_0, versions, POLICY_STAMP, true);
    Dependency dependency1 = new Dependency(ROUTE_1, BINDING_1, CONNECTION_1, versions, POLICY_STAMP, true);
    TargetPlan target0 = new TargetPlan(0, "t0", ROUTE_0, BINDING_0, CONTEXT_0, "live", "player_s0", List.of(),
        versions, POLICY_STAMP, "MYSQL", dependency0, binding0);
    TargetPlan target1 = new TargetPlan(1, "t1", ROUTE_1, BINDING_1, CONTEXT_1, "live", "player_s1", List.of(),
        versions, POLICY_STAMP, "MYSQL", dependency1, binding1);
    return new Plan("mtp-1", DATASET_ID, "players", "players", "PLANNED", "ALL_REQUIRED_FAIL_CLOSED",
        new QuerySnapshot(List.of("player_id"), List.of(), List.of(), 2), List.of(target0, target1),
        "digest", Instant.EPOCH);
  }

  /** Describe evidence of one target: one visible result column; the value type is the caller's frozen evidence. */
  private static TargetEvidence evidence(int ordinal, String physical, ValueType type, String nativeType) {
    ColumnEvidence visible = new ColumnEvidence(ordinal, "player_id", physical, type, nativeType, true, true,
        Instant.EPOCH, CONNECTION_VERSION);
    return new TargetEvidence(ordinal, TargetState.DESCRIBED, 1, 0, List.of(visible), List.of(physical),
        List.of(physical));
  }

  private static MultiTargetDescribeOutcome describeOutcome(Plan plan, ValueType type, String nativeType) {
    List<TargetEvidence> evidence = new ArrayList<>();
    for (TargetPlan target : plan.targets())
      evidence.add(evidence(target.ordinal(), "pid" + target.ordinal(), type, nativeType));
    MultiTargetDescribeResult result = new MultiTargetDescribeResult(plan.planId(), ReadMode.UNORDERED,
        DedupMode.NONE, MultiTargetDescribeResult.PlanState.DESCRIBED, plan.targetCount(), 500, evidence,
        List.of("player_id", MultiTargetFieldSets.TARGET_COLUMN));
    return new MultiTargetDescribeOutcome(result, null, List.copyOf(evidence), plan.targetCount());
  }

  /** A real describe budget with a narrow byte pool: the package-level fixture of the byte-budget boundaries. */
  private void wireBudget(int byteLimit) {
    doAnswer(invocation -> new MultiTargetDescribeBudget(invocation.getArgument(1, Duration.class), byteLimit,
        invocation.getArgument(3, AtomicBoolean.class)))
        .when(describer).budget(any(), any(), anyInt(), any());
  }

  /** A real describe budget over a short, caller-controlled window, used for the controlled deadline crossing. */
  private void wireBudgetWindow(Duration window) {
    doAnswer(invocation -> new MultiTargetDescribeBudget(window, MultiTargetReadRunner.RAW_BYTE_POOL,
        invocation.getArgument(3, AtomicBoolean.class)))
        .when(describer).budget(any(), any(), anyInt(), any());
  }

  private void wireSuccess(Plan plan) {
    wired = plan;
    when(planner.plan(any())).thenReturn(plan);
    wireBudget(MultiTargetReadRunner.RAW_BYTE_POOL);
    when(describer.describeForRead(any(), any(), any())).thenReturn(describeOutcome(plan, ValueType.INTEGER, "INT"));
    when(catalog.require(DATASET_ID)).thenReturn(dataset());
    when(catalog.view(any(Dataset.class))).thenReturn(datasetView(DATASET_VERSION));
    when(routing.resolve(DATASET_ID, CONTEXT_0)).thenReturn(resolved(ROUTE_0, BINDING_0, CONNECTION_0));
    when(routing.resolve(DATASET_ID, CONTEXT_1)).thenReturn(resolved(ROUTE_1, BINDING_1, CONNECTION_1));
    when(connections.require(CONNECTION_0)).thenReturn(connection(CONNECTION_VERSION));
    when(connections.require(CONNECTION_1)).thenReturn(connection(CONNECTION_VERSION));
    when(connections.lease(CONNECTION_0)).thenReturn(lease0);
    when(connections.lease(CONNECTION_1)).thenReturn(lease1);
    when(lease0.session()).thenReturn(session0);
    when(lease1.session()).thenReturn(session1);
  }

  private static Dataset dataset() {
    Dataset dataset = new Dataset();
    dataset.setId(DATASET_ID);
    dataset.setGameId(5L);
    dataset.setVersion(DATASET_VERSION);
    return dataset;
  }

  private static DatasetView datasetView(long version) {
    return new DatasetView(DATASET_ID, 5L, "players", "players", List.of(), version);
  }

  private static Resolution resolved(long routeId, long bindingId, long connectionId) {
    boolean first = routeId == ROUTE_0;
    RouteView route = new RouteView(routeId, DATASET_ID, bindingId, "r", null, 0, true, ROUTE_VERSION);
    BindingView binding = new BindingView(bindingId, DATASET_ID, connectionId, "b", "live",
        first ? "player_s0" : "player_s1", List.of(new FieldMapping("player_id", first ? "pid0" : "pid1")), List.of(),
        List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    return new Resolution("RESOLVED", route, binding, List.of(), List.of(), Map.of("dataset", DATASET_VERSION,
        "route", ROUTE_VERSION, "binding", BINDING_VERSION, "connection", CONNECTION_VERSION));
  }

  private static DataSource connection(long version) {
    DataSource source = new DataSource();
    source.setConfigVersion(version);
    source.setEnabled(true);
    return source;
  }

  private static Map<String, Object> row0(Object value) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("pid0", value);
    return row;
  }

  private static Map<String, Object> row1(Object value) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("pid1", value);
    return row;
  }

  /** The repeated row values of the wide-scan cases: {@code count} real rows of one physical column. */
  private static Object[] rows(int count, String physical) {
    Object[] values = new Object[count];
    for (int index = 0; index < count; index++) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put(physical, index);
      values[index] = row;
    }
    return values;
  }

  private static MultiTargetReadRequest request(int limit) {
    ExpectedVersions versions =
        new ExpectedVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    return new MultiTargetReadRequest(DATASET_ID,
        List.of(new TargetRef(ROUTE_0, BINDING_0, CONTEXT_0, versions),
            new TargetRef(ROUTE_1, BINDING_1, CONTEXT_1, versions)),
        List.of("player_id"), List.of(), List.of(), limit, ReadMode.UNORDERED, DedupMode.NONE);
  }

  /** Re-freezes the wired plan's query snapshot with the caller's plan-level output limit of this test. */
  private static Plan withLimit(Plan plan, int limit) {
    QuerySnapshot query = new QuerySnapshot(plan.query().fields(), plan.query().filters(), plan.query().sort(), limit);
    return new Plan(plan.planId(), plan.datasetId(), plan.datasetKey(), plan.datasetName(), plan.state(),
        plan.completenessRule(), query, plan.targets(), plan.auditDigest(), plan.createdAt());
  }

  private MultiTargetReadResult run(int limit) {
    when(planner.plan(any())).thenReturn(withLimit(wired, limit));
    return runner.preview(request(limit), Duration.ofSeconds(30), new AtomicBoolean(false));
  }

  private void expectRejection(int limit, Code code) {
    assertThatThrownBy(() -> run(limit)).isInstanceOfSatisfying(MultiTargetRejection.class,
        rejection -> assertThat(rejection.reason()).isEqualTo(code));
  }

  /** A cursor of one session that answers with the given rows and then reports its own end. */
  private static QueryCursor openCursor(DataConnector.Session session, Object... values) throws Exception {
    QueryCursor cursor = mock(QueryCursor.class);
    AtomicInteger index = new AtomicInteger();
    when(cursor.next()).thenAnswer(invocation -> index.get() < values.length ? values[index.getAndIncrement()] : null);
    when(session.openVerifiedCursor(any(), any(), any(), any())).thenReturn(cursor);
    return cursor;
  }

  // ---------------------------------------------------------------- dependency gate

  @Test void revocationAfterDescribeIsRefusedBeforeTheFirstRowIsRead() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    doThrow(new AccessDeniedException("grant removed after describe"))
        .when(datasetAuthorization).require(anyLong(), any());

    expectRejection(2, Code.REVOKED);

    verify(session0, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(connections, never()).lease(anyLong());
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.REVOKED.code()), eq(2), eq(0), eq(0), eq(0), eq(0));
  }

  @Test void datasetVersionDriftWhileTheFirstTargetClosesIsRefusedBeforeTheBatchIsHandedOut() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, row0(11));
    doAnswer(invocation -> {
      when(catalog.view(any(Dataset.class))).thenReturn(datasetView(DATASET_VERSION + 1));
      return null;
    }).when(cursor0).close();

    expectRejection(2, Code.REBINDED);

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
  }

  @Test void fieldPolicyStampChangeAfterTheReadIsRefusedInsteadOfRebindingSilently() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, row0(11));
    QueryCursor cursor1 = openCursor(session1, row1(21));
    doAnswer(invocation -> {
      when(results.datasetPolicyStamp(any())).thenReturn("policy-stamp-v2");
      return null;
    }).when(cursor1).close();

    expectRejection(2, Code.REBINDED);

    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.REBINDED.code()), eq(2), eq(2), eq(2), eq(2), eq(2));
  }

  @Test void revokedReadAuthorisationAfterTheReadIsItsOwnStableCode() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor1 = openCursor(session1, row1(21));
    openCursor(session0, row0(11));
    doAnswer(invocation -> {
      doThrow(new AccessDeniedException("revoked")).when(authorization).require(any(), anyString());
      return null;
    }).when(cursor1).close();

    expectRejection(2, Code.REVOKED);

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.REVOKED.code()), eq(2), eq(2), eq(2), eq(2), eq(2));
  }

  @Test void connectionVersionDriftBeforeOpeningFailsBeforeAnyRowQuery() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(connections.require(CONNECTION_1)).thenReturn(connection(CONNECTION_VERSION + 1));
    openCursor(session0, row0(11));

    expectRejection(2, Code.REBINDED);

    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(1), eq(Code.REBINDED.code()), eq(2), eq(1), eq(1), eq(1), eq(1));
  }

  @Test void unchangedDependenciesKeepTheBatchAndFetchFieldsOncePerTarget() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    openCursor(session0, row0(11));
    openCursor(session1, row1(21));

    MultiTargetReadResult result = run(2);

    assertThat(result.rows()).hasSize(2);
    assertThat(result.fieldsCalls()).isEqualTo(2);
    verify(planner, times(1)).plan(any());
    verify(describer, times(1)).describeForRead(any(), any(), any());
    verify(audit, never()).rejected(any(), anyLong());
  }

  // ---------------------------------------------------------------- plan-level budgets

  @Test void theCallerLimitIsThePlanLevelBatchLimitAndNotAPerTargetQuota() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor1 = openCursor(session1, row1(21), row1(22));
    openCursor(session0, row0(11), row0(12), row0(13));

    MultiTargetReadResult result = run(2);

    assertThat(result.outputRows()).isEqualTo(2);
    assertThat(result.rows()).hasSize(2);
    assertThat(result.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 0);
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(3);
    verify(cursor1, never()).next();
    assertThat(result.targets().get(1).state()).isEqualTo(TargetReadState.NOT_RUN);
    assertThat(result.targets().get(1).rowQueries()).isZero();
  }

  @Test void theOutputLimitIsARunningTotalAcrossTargetsAndHasMoreNeedsARealExclusion() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    openCursor(session0, row0(11), row0(12));
    QueryCursor cursor1 = openCursor(session1, row1(21), row1(22));

    MultiTargetReadResult result = run(3);

    assertThat(result.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 0, 1);
    assertThat(result.outputRows()).isEqualTo(3);
    assertThat(result.rawRows()).isEqualTo(4);
    assertThat(result.hasMore()).isTrue();
    assertThat(result.targets().get(0).state()).isEqualTo(TargetReadState.READ);
    assertThat(result.targets().get(1).state()).isEqualTo(TargetReadState.READ);
    assertThat(result.targets().get(1).hasMore()).isTrue();
    verify(cursor1, times(2)).next();
  }

  @Test void aRowAlreadyFetchedIsCountedAsScannedEvenWhenItOverflowsTheRawBytePool() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(describer.describeForRead(any(), any(), any()))
        .thenReturn(describeOutcome(plan, ValueType.STRING, "LONGTEXT"));
    QueryCursor cursor0 = openCursor(session0, row0("x".repeat(1_000_001)));

    expectRejection(2, Code.BUDGET);

    verify(cursor0, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.BUDGET.code()), eq(2), eq(1), eq(1), eq(1), eq(1));
  }

  @Test void rawBytesExactlyAtTheSharedPoolAreAdmittedAndOneMoreByteFails() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    int rowBytes = json.writeValueAsBytes(row0(11)).length;
    wireBudget(rowBytes);
    openCursor(session0, row0(11));
    openCursor(session1);

    MultiTargetReadResult result = run(1);

    assertThat(result.rawRows()).isEqualTo(1);
    assertThat(result.rawBytes()).isEqualTo(rowBytes);
    assertThat(result.rows()).hasSize(1);
  }

  @Test void oneRawByteMoreThanTheSharedPoolFailsWithoutErasingTheScannedRow() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    int rowBytes = json.writeValueAsBytes(row0(11)).length;
    wireBudget(rowBytes - 1);
    QueryCursor cursor0 = openCursor(session0, row0(11));

    expectRejection(1, Code.BUDGET);

    verify(cursor0, times(1)).next();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.BUDGET.code()), eq(2), eq(1), eq(1), eq(1), eq(1));
  }

  @Test void outputBytesExactlyAtTheirOwnCeilingAreAdmittedWhileTheRawPoolStaysTiny() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    int valueLength = 1_000_000 - json.writeValueAsBytes(logicalShape()).length;
    wireMask("y".repeat(valueLength));
    openCursor(session0, row0("seed"));
    openCursor(session1);

    MultiTargetReadResult result = run(1);

    assertThat(result.outputBytes()).isEqualTo(1_000_000);
    assertThat(result.outputRows()).isEqualTo(1);
    assertThat(result.rawBytes()).isLessThan(100);
    assertThat(result.rawRows()).isEqualTo(1);
  }

  @Test void oneOutputByteMoreThanTheIndependentCeilingFailsWhileRawBytesStayTiny() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    int valueLength = 1_000_000 - json.writeValueAsBytes(logicalShape()).length + 1;
    wireMask("y".repeat(valueLength));
    QueryCursor cursor0 = openCursor(session0, row0("seed"));

    expectRejection(1, Code.BUDGET);

    verify(cursor0, times(1)).next();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.BUDGET.code()), eq(2), eq(1), eq(1), eq(1), eq(1));
  }

  /** A legitimate masking expansion: the raw row stays tiny while the delivered logical value grows. */
  private void wireMask(String masked) {
    when(policies.decide("dataset/7", "player_id", FieldPolicyService.Action.VIEW))
        .thenReturn(new FieldPolicyService.Decision(true, true, "***", "masked"));
    when(policies.mask(anyString(), anyString())).thenReturn(masked);
  }

  private static Map<String, Object> logicalShape() {
    Map<String, Object> shape = new LinkedHashMap<>();
    shape.put("player_id", "");
    shape.put(MultiTargetFieldSets.TARGET_COLUMN, 0);
    return shape;
  }

  @Test void exactlyThePlanLevelScanBudgetIsAdmittedAndProvesHasMore() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, rows(MultiTargetReadBudget.RAW_ROWS, "pid0"));

    MultiTargetReadResult result = run(MultiTargetReadBudget.RAW_ROWS - 1);

    assertThat(result.rawRows()).isEqualTo(MultiTargetReadBudget.RAW_ROWS);
    assertThat(result.outputRows()).isEqualTo(MultiTargetReadBudget.RAW_ROWS - 1);
    assertThat(result.hasMore()).isTrue();
    verify(cursor0, times(MultiTargetReadBudget.RAW_ROWS)).next();
  }

  @Test void oneRawRowMoreThanTheScanBudgetIsRefusedInsteadOfBeingGranted() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, rows(MultiTargetReadBudget.RAW_ROWS + 1, "pid0"));

    expectRejection(MultiTargetReadBudget.RAW_ROWS, Code.BUDGET);

    verify(cursor0, times(MultiTargetReadBudget.RAW_ROWS)).next();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.BUDGET.code()), eq(2), eq(1), eq(1), eq(1), eq(MultiTargetReadBudget.RAW_ROWS));
  }

  // ---------------------------------------------------------------- dispatch facts

  @Test void aGuardRefusalAfterTheRowQueryWasDispatchedKeepsTheDispatchFact() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    wireSuccess(plan);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenAnswer(invocation -> {
      cancelled.set(true);
      try {
        invocation.getArgument(3, Runnable.class).run();
      } catch (RuntimeException guard) {
        guard.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.DISPATCH_FAILED, true));
        throw guard;
      }
      throw new AssertionError("the guard must refuse");
    });

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(-1), eq(Code.CANCELLED.code()), eq(2), eq(1), eq(1), eq(1), eq(0));
  }

  @Test void aGuardRefusalBeforeTheRowQueryKeepsTheZeroFact() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    wireSuccess(plan);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenAnswer(invocation -> {
      cancelled.set(true);
      try {
        invocation.getArgument(3, Runnable.class).run();
      } catch (RuntimeException guard) {
        guard.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false));
        throw guard;
      }
      throw new AssertionError("the guard must refuse");
    });

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(-1), eq(Code.CANCELLED.code()), eq(2), eq(1), eq(0), eq(0), eq(0));
  }

  @Test void aReusedGuardExceptionAnswersWithTheCurrentOpenFactOnly() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    wireSuccess(plan);
    MultiTargetRejection reused = MultiTargetRejection.of(Code.CANCELLED, "", 0, MultiTargetRejection.NO_TARGET_ORDINAL);
    reused.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.DISPATCH_FAILED, true));
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenAnswer(invocation -> {
      cancelled.set(true);
      reused.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false));
      throw reused;
    });

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(-1), eq(Code.CANCELLED.code()), eq(2), eq(1), eq(0), eq(0), eq(0));
  }

  @Test void firstTargetSuccessSecondTargetFailureFailsThePlanAndClosesEveryTakenResource() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, row0(11));
    when(session1.openVerifiedCursor(any(), any(), any(), any()))
        .thenThrow(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false, null));

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), new AtomicBoolean(false)))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.SOURCE_FAILED);
          assertThat(rejection.failedOrdinal()).isEqualTo(1);
          assertThat(rejection.getMessage()).doesNotContain("player_s", "live");
        });

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(1), eq(Code.SOURCE_FAILED.code()), eq(2), eq(2), eq(1), eq(1), eq(1));
  }

  @Test void leaseFailureOfARequiredTargetCountsTheAttemptButNoRowQuery() {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(connections.lease(CONNECTION_0)).thenThrow(new IllegalStateException("pool exhausted"));

    expectRejection(2, Code.SOURCE_FAILED);

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.SOURCE_FAILED.code()), eq(2), eq(1), eq(0), eq(0), eq(0));
  }

  @Test void schemaDriftOfTheVerifiedCursorIsItsOwnStableCodeAndCountsAsDispatched() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenThrow(
        new VerifiedCursorException(VerifiedCursorException.Reason.SCHEMA_DRIFT, true, null));

    expectRejection(2, Code.SCHEMA_DRIFT);

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.SCHEMA_DRIFT.code()), eq(2), eq(1), eq(1), eq(1), eq(0));
  }

  // ---------------------------------------------------------------- unified adjudication

  @Test void cancellationAtTheRowInteractionPointWinsOverEveryOtherCode() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    wireSuccess(plan);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenAnswer(invocation -> {
      QueryCursor cursor = mock(QueryCursor.class);
      when(cursor.next()).thenAnswer(call -> {
        cancelled.set(true);
        return row0(11);
      });
      return cursor;
    });

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(lease0, times(1)).close();
    verify(lease1, never()).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(-1), eq(Code.CANCELLED.code()), eq(2), eq(1), eq(1), eq(1), eq(1));
  }

  @Test void cancellationDuringTheCloseOfAFailedTargetOutranksTheSourceFailure() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    wireSuccess(plan);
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
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.CANCELLED.code()), eq(2), eq(1), eq(1), eq(1), eq(0));
  }

  @Test void aPlainSourceFailureWithoutCancellationStaysASourceFailure() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = mock(QueryCursor.class);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenReturn(cursor0);
    when(cursor0.next()).thenThrow(new java.sql.SQLException("controlled source failure"));

    expectRejection(2, Code.SOURCE_FAILED);

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.SOURCE_FAILED.code()), eq(2), eq(1), eq(1), eq(1), eq(0));
  }

  @Test void cancellationObservedDuringTheTerminalDependencyReviewOutranksTheRevocation() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    AtomicBoolean closingDone = new AtomicBoolean(false);
    wireSuccess(plan);
    QueryCursor cursor1 = openCursor(session1, row1(21));
    openCursor(session0, row0(11));
    doAnswer(invocation -> {
      closingDone.set(true);
      return null;
    }).when(cursor1).close();
    doAnswer(invocation -> {
      if (closingDone.get()) {
        cancelled.set(true);
        throw new AccessDeniedException("revoked while cancelling");
      }
      return null;
    }).when(datasetAuthorization).require(anyLong(), any());

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(cursor1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.CANCELLED.code()), eq(2), eq(2), eq(2), eq(2), eq(2));
  }

  /**
   * H05-READ-GUARD-01 (R3), failure A: after a successful describe the field-policy evaluation itself fails on its
   * own repository. That call is an execution collaborator, not a domain rejection, so the plan still has to reach
   * one terminal record - carrying the describe facts that really happened and nothing from the row phase.
   */
  @Test void aFieldPolicyStoreFailureAfterDescribeFailsThePlanWithOneTerminalRecord() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(policies.decide(anyString(), anyString(), any()))
        .thenThrow(new DataAccessResourceFailureException("controlled policy store failure"));

    expectRejection(2, Code.SOURCE_FAILED);

    verify(session0, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(session1, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(connections, never()).lease(anyLong());
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(MultiTargetRejection.NO_TARGET_ORDINAL), eq(Code.SOURCE_FAILED.code()), eq(2), eq(0), eq(0), eq(0), eq(0));
  }

  @Test void aCancellationInsideTheFailingPolicyStoreCallOutranksIt() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    wireSuccess(plan);
    when(policies.decide(anyString(), anyString(), any())).thenAnswer(invocation -> {
      cancelled.set(true);
      throw new DataAccessResourceFailureException("controlled policy store failure");
    });

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(connections, never()).lease(anyLong());
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(MultiTargetRejection.NO_TARGET_ORDINAL), eq(Code.CANCELLED.code()), eq(2), eq(0), eq(0), eq(0), eq(0));
  }

  /**
   * The same policy evaluation inside an already crossed deadline: the counter-fact must stay a deadline, not become
   * an ordinary source failure. The window is {@code Duration.ofNanos(1)}, so the deadline is crossed before the
   * first target is entered; no sleeping and no "total elapsed time was short" argument is used.
   */
  @Test void aCrossedDeadlineOutranksAFailingPolicyStoreCall() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    wireBudgetWindow(Duration.ofNanos(1));
    when(policies.decide(anyString(), anyString(), any()))
        .thenThrow(new DataAccessResourceFailureException("controlled policy store failure"));

    expectRejection(2, Code.TIMEOUT);

    verify(connections, never()).lease(anyLong());
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(MultiTargetRejection.NO_TARGET_ORDINAL), eq(Code.TIMEOUT.code()), eq(2), eq(0), eq(0), eq(0), eq(0));
  }

  /**
   * H05-READ-GUARD-01 (R3), failure B: both targets really drained their cursors (an explicit {@code next()=null},
   * never Mockito's unstubbed empty map) and closed once, and then the final all-dependency review cannot read the
   * authorisation store. The row-phase facts and the known target ordinal must survive the new failure path.
   */
  @Test void anAuthorizationStoreFailureDuringTheFinalReviewKeepsTheRealFactsAndClosesEveryResource() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean closingDone = new AtomicBoolean(false);
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0);
    QueryCursor cursor1 = openCursor(session1);
    doAnswer(invocation -> {
      closingDone.set(true);
      return null;
    }).when(cursor1).close();
    doAnswer(invocation -> {
      if (closingDone.get()) throw new DataAccessResourceFailureException("controlled authorization store failure");
      return null;
    }).when(datasetAuthorization).require(anyLong(), any());

    expectRejection(2, Code.SOURCE_FAILED);

    verify(cursor0, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).next();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.SOURCE_FAILED.code()), eq(2), eq(2), eq(2), eq(2), eq(0));
  }

  @Test void aCancellationInsideTheFailingFinalAuthorizationCallOutranksIt() throws Exception {
    Plan plan = twoTargetPlan();
    AtomicBoolean cancelled = new AtomicBoolean(false);
    AtomicBoolean closingDone = new AtomicBoolean(false);
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0);
    QueryCursor cursor1 = openCursor(session1);
    doAnswer(invocation -> {
      closingDone.set(true);
      return null;
    }).when(cursor1).close();
    doAnswer(invocation -> {
      if (closingDone.get()) {
        cancelled.set(true);
        throw new DataAccessResourceFailureException("controlled authorization store failure");
      }
      return null;
    }).when(datasetAuthorization).require(anyLong(), any());

    assertThatThrownBy(() -> runner.preview(request(2), Duration.ofSeconds(30), cancelled))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CANCELLED));

    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.CANCELLED.code()), eq(2), eq(2), eq(2), eq(2), eq(0));
  }

  @Test void aCrossedSharedDeadlineOutranksAnOrdinarySourceFailure() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    wireBudgetWindow(Duration.ofMillis(30));
    long start = System.nanoTime();
    QueryCursor cursor0 = mock(QueryCursor.class);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenReturn(cursor0);
    when(cursor0.next()).thenAnswer(invocation -> {
      while (System.nanoTime() - start < 60_000_000L) Thread.onSpinWait();
      return row0(11);
    });

    expectRejection(2, Code.TIMEOUT);

    verify(cursor0, times(1)).close();
    verify(lease0, times(1)).close();
  }

  @Test void aCloseFailureFailsThePlanAndNeverWritesTheRestrictedSuccess() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, row0(11));
    doThrow(new java.sql.SQLException("controlled close failure")).when(cursor0).close();

    expectRejection(2, Code.SOURCE_FAILED);

    verify(lease0, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_FAILED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(0), eq(Code.SOURCE_FAILED.code()), eq(2), eq(1), eq(1), eq(1), eq(1));
  }

  // ---------------------------------------------------------------- restricted success terminal

  @Test void aTargetWithoutRowsWritesOneRestrictedPreviewFinishedTerminal() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0);
    QueryCursor cursor1 = openCursor(session1);

    MultiTargetReadResult result = run(2);

    assertThat(result.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED);
    assertThat(result.completeness()).isEqualTo(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW);
    assertThat(result.exportable()).isFalse();
    assertThat(result.continuationSupported()).isFalse();
    assertThat(result.rows()).isEmpty();
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isZero();
    assertThat(result.targets()).allSatisfy(target -> assertThat(target.state()).isEqualTo(TargetReadState.READ));
    verify(cursor0, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("mtp-1"), eq(DATASET_ID),
        eq(2), eq(-1), eq(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW), eq(2), eq(2), eq(2), eq(2), eq(0));
  }

  @Test void anUnfilledWindowWritesOneRestrictedPreviewFinishedTerminalWithoutAProbe() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, row0(11));
    QueryCursor cursor1 = openCursor(session1, row1(21));

    MultiTargetReadResult result = run(5);

    assertThat(result.rows()).hasSize(2);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isEqualTo(2);
    assertThat(result.targets()).allSatisfy(target -> assertThat(target.hasMore()).isFalse());
    verify(cursor0, times(2)).next();
    verify(cursor1, times(2)).next();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("mtp-1"), eq(DATASET_ID),
        eq(2), eq(-1), eq(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW), eq(2), eq(2), eq(2), eq(2), eq(2));
  }

  @Test void aFullWindowWithAProvenProbeWritesOnlyTheRestrictedPreviewFinishedTerminal() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0, row0(11), row0(12), row0(13));

    MultiTargetReadResult result = run(2);

    assertThat(result.rows()).extracting(row -> row.get("player_id")).containsExactly(11, 12);
    assertThat(result.rows()).extracting(row -> row.get("__gm_target")).containsExactly(0, 0);
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(3);
    assertThat(result.outputRows()).isEqualTo(2);
    assertThat(result.planState()).isEqualTo(MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED);
    verify(cursor0, times(3)).next();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("mtp-1"), eq(DATASET_ID),
        eq(2), eq(-1), eq(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW), eq(2), eq(1), eq(1), eq(1), eq(3));
    verifyNoCompletionTerminal();
    verify(audit, never()).started(any(), anyLong(), anyInt());
  }

  /**
   * H05-READ-AUDIT-02 (R4): the success terminal audit write itself fails on its own store. The whole execution
   * already succeeded - both targets drained and closed, the final review passed - so this failure belongs to the
   * audit store, not to any execution collaborator. The original exception must leave the runner as itself: it is
   * never normalized to {@code SOURCE_FAILED}, never converted to a {@link MultiTargetRejection}, and no second
   * failed terminal may be written on top of the one PREVIEW_FINISHED call that failed.
   */
  @Test void aFailingSuccessTerminalAuditPropagatesAsItselfWithoutASecondTerminal() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = openCursor(session0);
    QueryCursor cursor1 = openCursor(session1);
    IllegalStateException auditStoreFailure = new IllegalStateException("controlled audit store failure");
    doThrow(auditStoreFailure).when(audit).terminal(eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("mtp-1"),
        eq(DATASET_ID), eq(2), eq(MultiTargetRejection.NO_TARGET_ORDINAL),
        eq(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW), eq(2), eq(2), eq(2), eq(2), eq(0));

    assertThatThrownBy(() -> run(2)).isSameAs(auditStoreFailure);

    verify(cursor0, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("mtp-1"), eq(DATASET_ID),
        eq(2), eq(MultiTargetRejection.NO_TARGET_ORDINAL), eq(MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW),
        eq(2), eq(2), eq(2), eq(2), eq(0));
    verify(audit, never()).terminal(eq(MultiTargetAudit.ACTION_FAILED), any(), anyLong(), anyInt(), anyInt(),
        any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    verify(audit, never()).terminal(eq(MultiTargetAudit.ACTION_CANCELLED), any(), anyLong(), anyInt(), anyInt(),
        any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    verify(audit, never()).terminal(eq(MultiTargetAudit.ACTION_COMPLETED), any(), anyLong(), anyInt(), anyInt(),
        any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    verify(audit, never()).rejected(any(), anyLong());
    verify(audit, never()).started(any(), anyLong(), anyInt());
  }

  @Test void aRejectionTerminalIsTheOnlyTerminalAndNeverTheRestrictedSuccess() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(session0.openVerifiedCursor(any(), any(), any(), any()))
        .thenThrow(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false, null));

    expectRejection(2, Code.SOURCE_FAILED);

    verify(audit, never()).terminal(eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), any(), anyLong(), anyInt(),
        anyInt(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
    verifyNoCompletionTerminal();
  }

  /** Only R6 E14 may ever write the completion action; this endpoint must never produce it. */
  private void verifyNoCompletionTerminal() {
    verify(audit, never()).terminal(eq(MultiTargetAudit.ACTION_COMPLETED), any(), anyLong(), anyInt(), anyInt(),
        any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt());
  }

  // ---------------------------------------------------------------- masked output boundary

  @Test void maskedAndDeniedFieldsKeepTheSingleTargetBoundary() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    when(policies.decide("dataset/7", "player_id", FieldPolicyService.Action.VIEW))
        .thenReturn(new FieldPolicyService.Decision(true, true, "***", "masked"));
    openCursor(session0, row0("secret-value"));
    openCursor(session1, row1("other"));
    when(policies.mask("secret-value", "***")).thenReturn("m***d");

    MultiTargetReadResult result = run(2);

    assertThat(result.rows().get(0)).containsEntry("player_id", "m***d").containsEntry("__gm_target", 0);
    verify(policies, times(1)).mask("secret-value", "***");
  }

  @Test void normalizedTypeFactsSurviveTheMappingUntouched() throws Exception {
    Plan plan = twoTargetPlan();
    wireSuccess(plan);
    QueryCursor cursor0 = mock(QueryCursor.class);
    when(session0.openVerifiedCursor(any(), any(), any(), any())).thenReturn(cursor0);
    QueryCursor cursor1 = openCursor(session1, row1(BigInteger.TWO.pow(64)), row1(null), row1(777));
    when(cursor0.next()).thenReturn(row0(new BigDecimal("12345.60")), row0(BigInteger.valueOf(9_000_000_000L)),
        row0(""), (Map<String, Object>) null);

    MultiTargetReadResult result = run(5);

    assertThat(result.rows().get(0)).containsEntry("player_id", new BigDecimal("12345.60"));
    assertThat(result.rows().get(1)).containsEntry("player_id", BigInteger.valueOf(9_000_000_000L));
    assertThat(result.rows().get(2)).containsEntry("player_id", "");
    assertThat(result.rows().get(3)).containsEntry("player_id", BigInteger.TWO.pow(64));
    assertThat(result.rows().get(4)).containsEntry("player_id", null).containsEntry("__gm_target", 1);
    assertThat(result.rawRows()).isEqualTo(6);
    assertThat(result.outputRows()).isEqualTo(5);
    assertThat(result.targets().get(0).hasMore()).isFalse();
    assertThat(result.targets().get(1).hasMore()).isTrue();
    verify(cursor1, times(3)).next();
  }

  // ---------------------------------------------------------------- describe failure

  @Test void aFailedDescribeKeepsItsFieldsFactsAndWritesOneTerminalRecordWithNoRowFacts() {
    Plan plan = twoTargetPlan();
    when(planner.plan(any())).thenReturn(plan);
    wired = plan;
    wireBudget(MultiTargetReadRunner.RAW_BYTE_POOL);
    MultiTargetRejection failure = MultiTargetRejection.of(Code.CONTRACT_MISMATCH, "mtp-1", 2, 1);
    when(describer.describeForRead(any(), any(), any()))
        .thenReturn(new MultiTargetDescribeOutcome(null, failure, List.of(), 1));

    expectRejection(2, Code.CONTRACT_MISMATCH);

    verify(audit, times(1)).terminal(eq(MultiTargetAudit.ACTION_REJECTED), eq("mtp-1"), eq(DATASET_ID), eq(2),
        eq(1), eq(Code.CONTRACT_MISMATCH.code()), eq(1), eq(0), eq(0), eq(0), eq(0));
    verify(connections, never()).lease(anyLong());
  }
}
