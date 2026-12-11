package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.DataObject;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Probe;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.model.DataSource;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.SavedQuerySnapshot;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinExecuteFailure.Code;
import com.gmweb.routing.JoinExecuteFailure.SideFacts;
import com.gmweb.routing.JoinPlan.BudgetSpec;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinPlan.SidePlan;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.PreviewPlan;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Decision;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Contract of the bounded-join executor (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §2/§3/§4/§5).
 *
 * <p>Only the storage, connector and audit ports are mocked. The plan is the one the accepted planner built, the
 * describe evidence is the one the accepted describer produced from one real {@code fields()} call per side, and the
 * key encoder, the dependency review, the budget, the terminal adjudication and the state machine are all the production
 * ones. The cursors are scripted rather than mocked, so the exact-fit EOF probe, a source failure inside that probe, an
 * unconfirmed completeness and a close failure are real events at real positions of the read loop instead of a single
 * "the mock throws" answer.</p>
 *
 * <p>Every failure case asserts four things together: the stable code, the side and the stage, the real call and row
 * facts, and that exactly one terminal record was written. No failure case asserts "no rows" on the thrown object,
 * because {@link JoinExecuteFailure} has no row accessor at all - the only type that carries rows is the completed
 * result, and a failure is therefore structurally unable to publish a partial row set.</p>
 */
class JoinExecutorTest {
  private static final long LEFT_DATASET = 7L;
  private static final long RIGHT_DATASET = 8L;
  private static final long LEFT_QUESTION = 11L;
  private static final long RIGHT_QUESTION = 12L;
  private static final long LEFT_ROUTE = 101L;
  private static final long RIGHT_ROUTE = 102L;
  private static final long LEFT_BINDING = 201L;
  private static final long RIGHT_BINDING = 202L;
  private static final long LEFT_CONNECTION = 51L;
  private static final long RIGHT_CONNECTION = 52L;
  private static final Context CTX = new Context(null, null, null, null);
  private static final Object EOF = new Object();
  private static final List<Field> DEFAULT_FIELDS = List.of(new Field("player_id", ValueType.STRING, null, false),
      new Field("name", ValueType.STRING, null, false), new Field("tag", ValueType.STRING, null, false));

  private AuthorizationService authorization;
  private QuestionService questions;
  private DatasetAuthorization datasetAuthorization;
  private DatasetCatalogService catalog;
  private DatasetRoutingService routing;
  private DatasetQueryPlanner planner;
  private DatasetFieldAccess fields;
  private FieldPolicyService policies;
  private DatasetResultMapper results;
  private DataConnectionService connections;
  private ConnectorCatalog connectors;
  private JoinAudit audit;
  private JoinPlanner join;
  private JoinDescriber describer;
  private JoinExecutor executor;
  private ConnectorSessions.Lease leftLease;
  private ConnectorSessions.Lease rightLease;
  private ScriptedSession leftSession;
  private ScriptedSession rightSession;
  private final Map<Long, DataSource> connectionRows = new LinkedHashMap<>();
  private final Map<Long, AtomicLong> configVersions = new LinkedHashMap<>();
  private final List<String> terminals = new ArrayList<>();

  @BeforeEach void setUp() throws Exception {
    authorization = mock(AuthorizationService.class);
    questions = mock(QuestionService.class);
    datasetAuthorization = mock(DatasetAuthorization.class);
    catalog = mock(DatasetCatalogService.class);
    routing = mock(DatasetRoutingService.class);
    planner = mock(DatasetQueryPlanner.class);
    fields = mock(DatasetFieldAccess.class);
    policies = mock(FieldPolicyService.class);
    results = mock(DatasetResultMapper.class);
    connections = mock(DataConnectionService.class);
    connectors = mock(ConnectorCatalog.class);
    audit = mock(JoinAudit.class);
    join = new JoinPlanner(authorization, questions, datasetAuthorization, catalog, routing, planner, fields,
        policies, results, connections, connectors, audit);
    describer = new JoinDescriber(catalog, routing, results, connections, datasetAuthorization, authorization);
    executor = new JoinExecutor(connections, catalog, routing, results, datasetAuthorization, authorization, policies,
        fields, audit);
    leftLease = mock(ConnectorSessions.Lease.class);
    rightLease = mock(ConnectorSessions.Lease.class);
    leftSession = new ScriptedSession(List.of(text("player_id"), text("name"), text("tag"), text("server_id")));
    rightSession = new ScriptedSession(List.of(text("reward_player_id"), text("reward_name"), text("reward_tag"),
        text("server_id")));
    when(leftLease.session()).thenReturn(leftSession);
    when(rightLease.session()).thenReturn(rightSession);
    DataConnector connector = mock(DataConnector.class);
    when(connector.capability())
        .thenReturn(new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, true, true, "mysql"));
    when(connectors.require(ConnectorType.MYSQL)).thenReturn(connector);
    when(connections.require(anyLong())).thenAnswer(call -> connection(call.getArgument(0)));
    when(connections.settings(any(DataSource.class))).thenAnswer(call -> settings());
    when(connections.lease(LEFT_CONNECTION)).thenReturn(leftLease);
    when(connections.lease(RIGHT_CONNECTION)).thenReturn(rightLease);
    when(fields.resource(anyLong())).thenAnswer(call -> "dataset:" + call.getArgument(0));
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new Decision(true, false, null, null));
    when(results.datasetPolicyStamp(any(DatasetView.class)))
        .thenAnswer(call -> "policy-" + ((DatasetView) call.getArgument(0)).id());
    when(catalog.view(any(Dataset.class)))
        .thenAnswer(call -> datasetView(((Dataset) call.getArgument(0)).getId()));
    org.mockito.Mockito.doAnswer(call -> terminals.add(call.getArgument(0) + "/" + call.getArgument(3)))
        .when(audit).terminal(anyString(), any(), anyString(), anyString());
    for (long id : List.of(LEFT_CONNECTION, RIGHT_CONNECTION)) {
      DataSource row = mock(DataSource.class);
      when(row.getId()).thenReturn(id);
      when(row.isEnabled()).thenReturn(true);
      when(row.getConfigVersion()).thenAnswer(call -> configVersions.get(id).get());
      connectionRows.put(id, row);
      configVersions.put(id, new AtomicLong(1L));
    }
    registerSides();
    authenticate("operator", "query:read");
  }

  @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

  // ---------------------------------------------------------------- accepted terminal

  /**
   * The exact-fit positive of design R3 §2.3/§3.3 (T1, J35, J40): both sides stop exactly on their row cap, the last
   * probe row fills the output window exactly, and the plan is still {@code COMPLETE} - because both sides then took the
   * bounded EOF probe that really answered {@code null} with a confirmed complete read, and the terminal review passed.
   */
  @Test void completesWhenBothSidesStopExactlyAtTheirRowCapAndTheOutputWindowIsExactlyFull() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 2), 2, 2);
    rightSession.script(build("1"), build("2"), EOF);
    leftSession.script(probe("1"), probe("2"), EOF);

    JoinExecuteResult result = execute(plan);

    assertThat(result.state()).isEqualTo(JoinExecuteResult.STATE_COMPLETED);
    assertThat(result.completeness()).isEqualTo(JoinExecuteResult.COMPLETE);
    assertThat(result.exportable()).isFalse();
    assertThat(result.outputRows()).isEqualTo(2);
    assertThat(result.scannedBuildRows()).isEqualTo(2);
    assertThat(result.scannedProbeRows()).isEqualTo(2);
    assertThat(result.rows()).hasSize(2);
    assertThat(result.rows().get(0)).containsEntry("player_id", "1").containsEntry("right.name", "b1");
    assertThat(result.rows().get(1)).containsEntry("player_id", "2").containsEntry("right.name", "b2");
    assertThat(result.columnCount()).isEqualTo(6);
    // Exactly reaching every cap is admitted, and the bounded EOF probe really happened on both sides.
    assertThat(rightSession.cursor.nextCalls).isEqualTo(3);
    assertThat(leftSession.cursor.nextCalls).isEqualTo(3);
    assertThat(result.facts().sides()).extracting(SideFacts::sideStatus)
        .containsExactly(JoinExecuteFailure.SIDE_EXHAUSTED, JoinExecuteFailure.SIDE_EXHAUSTED);
    assertThat(result.facts().fieldsCalls()).isEqualTo(2);
    assertThat(result.facts().dispatches()).isEqualTo(2);
    assertThat(result.facts().rowQueries()).isEqualTo(2);
    assertOneTerminal(JoinAudit.ACTION_COMPLETED, "COMPLETE");
  }

  /**
   * The side's scan cap is the plan's budget, not the saved query's own preview limit: the frozen side request still
   * carries that limit of one row and both sides are still read to their budgeted row count.
   */
  @Test void readsASideToItsBudgetAndNotToTheSavedPreviewLimit() throws Exception {
    Plan plan = withPreviewLimit(withBudget(planned(JoinType.INNER, "player_id", 5), 2, 2), 1);
    rightSession.script(build("1"), build("2"), EOF);
    leftSession.script(probe("1"), probe("2"), EOF);

    JoinExecuteResult result = execute(plan);

    assertThat(rightSession.lastRequest.limit()).isOne();
    assertThat(leftSession.lastRequest.limit()).isOne();
    assertThat(result.scannedBuildRows()).isEqualTo(2);
    assertThat(result.scannedProbeRows()).isEqualTo(2);
    assertThat(result.rows()).hasSize(2);
  }

  /** A one-to-many key is expanded in build arrival order and never folded; a repeated key stays a product. */
  @Test void expandsARepeatedKeyIntoItsProductInBuildArrivalOrder() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1", "first"), build("1", "second"), EOF);
    leftSession.script(probe("1"), EOF);

    JoinExecuteResult result = execute(plan);

    assertThat(result.rows()).hasSize(2);
    assertThat(result.rows().get(0)).containsEntry("right.name", "first");
    assertThat(result.rows().get(1)).containsEntry("right.name", "second");
  }

  /** A null key matches nothing on either side, and a LEFT join still delivers the probe row with explicit nulls. */
  @Test void neverMatchesANullKeyInEitherDirection() throws Exception {
    Plan inner = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build(null), EOF);
    leftSession.script(probe(null), EOF);

    assertThat(execute(inner).rows()).isEmpty();

    Plan leftJoin = withBudget(planned(JoinType.LEFT, "player_id", 10), 5, 5);
    rightSession.script(build(null), EOF);
    leftSession.script(probe(null), EOF);

    JoinExecuteResult result = execute(leftJoin);

    assertThat(result.rows()).hasSize(1);
    assertThat(result.rows().get(0)).containsEntry("player_id", null).containsEntry("right.name", null)
        .containsKey("right.tag");
  }

  /** A LEFT join's unmatched row is a real output row: it is charged and it counts against the output limit. */
  @Test void chargesAnUnmatchedLeftRowAsRealOutput() throws Exception {
    Plan plan = withBudget(planned(JoinType.LEFT, "player_id", 1), 5, 5);
    rightSession.script(build("1"), EOF);
    leftSession.script(probe("1"), probe("z"), EOF);

    JoinExecuteFailure failure = failure(plan);

    // The second probe row is a further candidate output row - the limit+1-th - so the plan fails instead of truncating.
    assertThat(failure.code()).isEqualTo("JOIN_BUDGET");
    assertThat(failure.reason()).isEqualTo(Code.BUDGET);
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
    assertThat(failure.facts().outputRows()).isEqualTo(1);
    assertThat(failure.facts().scannedProbeRows()).isEqualTo(2);
  }

  // ---------------------------------------------------------------- exact-fit budget boundaries

  /**
   * T2 / J38: the build side returns one row more than its cap. The row is charged as scanned first and the dimension is
   * judged afterwards, so the cap+1-th row is still counted, and the left side never takes a lease at all.
   */
  @Test void failsWithBudgetWhenTheBuildSideReturnsOneRowBeyondItsCap() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 1, 1);
    rightSession.script(build("1"), build("2"), EOF);

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_BUDGET");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_BUILD);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(2);
    assertThat(failure.facts().side(Side.LEFT).leaseAttempts()).isZero();
    assertThat(failure.facts().side(Side.LEFT).dispatches()).isZero();
    assertThat(failure.facts().side(Side.RIGHT).dispatches()).isOne();
    assertThat(rightSession.cursor.closes).isEqualTo(1);
    verify(rightLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_BUDGET");
  }

  /** T3 / J41: EOF was reached and no budget was crossed, but the cursor cannot confirm the read. */
  @Test void failsWithInputIncompleteWhenTheCursorCannotConfirmItsCompleteRead() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);
    rightSession.confirmsCompleteRead = false;

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_INPUT_INCOMPLETE");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_BUILD);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(1);
    assertThat(failure.facts().scannedProbeRows()).isZero();
    assertThat(rightSession.cursor.closes).isEqualTo(1);
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_INPUT_INCOMPLETE");
  }

  /** T4 / J42: the bounded EOF probe itself hits a source failure: a source failure, never an incompleteness verdict. */
  @Test void failsWithSourceFailedWhenTheEofProbeThrows() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), new IllegalStateException("driver refused the last fetch"));

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_BUILD);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(1);
    assertThat(failure.getMessage()).doesNotContain("driver refused");
    assertThat(rightSession.cursor.closes).isEqualTo(1);
    verify(rightLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_SOURCE_FAILED");
  }

  /**
   * J18: the current bucket still has members after the output window is exactly full. The next member is the limit+1-th
   * candidate, so the plan fails instead of skipping it to probe a later row or calling it a next page.
   */
  @Test void failsWithBudgetOnTheFirstCandidateAfterTheOutputWindowIsFull() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 1), 5, 5);
    rightSession.script(build("1", "first"), build("1", "second"), EOF);
    leftSession.script(probe("1"), EOF);

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_BUDGET");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_PROBE);
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
    assertThat(failure.facts().outputRows()).isEqualTo(1);
    assertThat(failure.facts().scannedProbeRows()).isEqualTo(1);
    // The bucket was not abandoned: the next probe row was never even read.
    assertThat(leftSession.cursor.nextCalls).isEqualTo(1);
    assertThat(leftSession.cursor.closes).isEqualTo(1);
    verify(leftLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_BUDGET");
  }

  /**
   * J19: the output window is exactly full and the remaining probe rows produce no further associated output. Reading
   * continues to EOF anyway, so {@code COMPLETE} is a proven statement about the whole input and not a truncated page.
   */
  @Test void keepsProvingTheProbeSideAfterTheOutputWindowIsExactlyFull() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 1), 5, 5);
    rightSession.script(build("1"), EOF);
    leftSession.script(probe("1"), probe("z"), probe("w"), EOF);

    JoinExecuteResult result = execute(plan);

    assertThat(result.completeness()).isEqualTo(JoinExecuteResult.COMPLETE);
    assertThat(result.outputRows()).isEqualTo(1);
    assertThat(result.scannedProbeRows()).isEqualTo(3);
    assertThat(leftSession.cursor.nextCalls).isEqualTo(4);
    assertOneTerminal(JoinAudit.ACTION_COMPLETED, "COMPLETE");
  }

  // ---------------------------------------------------------------- dependency and handover gates

  /**
   * S1 / J44: the right side is re-bound after its EOF and its close, before the left side opened anything. The handover
   * refuses with the right side's own code and the left side keeps zero new lease, open, dispatch and row query.
   */
  @Test void refusesAtTheHandoverWhenTheRightSideIsReboundBeforeTheLeftCursorOpens() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);
    rightSession.onClose = () -> configVersions.get(RIGHT_CONNECTION).set(2L);

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_PROBE);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().side(Side.LEFT).leaseAttempts()).isZero();
    assertThat(failure.facts().side(Side.LEFT).dispatches()).isZero();
    assertThat(failure.facts().side(Side.LEFT).rowQueries()).isZero();
    assertThat(failure.facts().side(Side.RIGHT).dispatches()).isOne();
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(1);
    verify(connections, never()).lease(LEFT_CONNECTION);
    assertThat(leftSession.verifiedOpens).isZero();
    assertThat(leftSession.fallbackOpens).isZero();
    assertThat(leftSession.reads).isZero();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_REBINDED");
  }

  /** S2 / J44: the same handover with a revoked right grant keeps the revocation's own code, not a drift. */
  @Test void refusesAtTheHandoverWhenTheRightSideIsRevokedBeforeTheLeftCursorOpens() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);
    rightSession.onClose = this::revokeGrant;

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_REVOKED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().side(Side.LEFT).leaseAttempts()).isZero();
    verify(connections, never()).lease(LEFT_CONNECTION);
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_REVOKED");
  }

  /**
   * S4 / J45: the left lease was really taken and the connector's own pre-dispatch guard refuses because the policy stamp
   * moved. The real lease attempt is kept, the dispatch and row-query facts stay zero, and the guard's own code survives.
   */
  @Test void keepsTheRealLeaseFactAndZeroDispatchWhenTheConnectorGuardRefusesBeforeTheRowQuery() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);
    leftSession.script(probe("1"), EOF);
    leftSession.refuseGuardBeforeDispatch = () -> org.mockito.Mockito.doReturn("policy-stamp-v2").when(results)
        .datasetPolicyStamp(any(DatasetView.class));

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_OPEN);
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
    assertThat(failure.facts().side(Side.LEFT).leaseAttempts()).isOne();
    assertThat(failure.facts().side(Side.LEFT).dispatches()).isZero();
    assertThat(failure.facts().side(Side.LEFT).rowQueries()).isZero();
    assertThat(failure.facts().side(Side.RIGHT).dispatches()).isOne();
    verify(leftLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_REBINDED");
  }

  /**
   * S6 / J46: the unchanged control of the handover - no drift, no extra rejection, no repeated describe, and the facts
   * accumulate exactly as they happened.
   */
  @Test void passesTheHandoverUnchangedAndNeverDescribesTwice() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);
    leftSession.script(probe("1"), EOF);

    JoinExecuteResult result = execute(plan);

    assertThat(result.completeness()).isEqualTo(JoinExecuteResult.COMPLETE);
    assertThat(leftSession.fieldsCalls).isEqualTo(1);
    assertThat(rightSession.fieldsCalls).isEqualTo(1);
    assertThat(leftSession.verifiedOpens).isOne();
    assertThat(rightSession.verifiedOpens).isOne();
    assertThat(result.facts().dispatches()).isEqualTo(2);
    assertOneTerminal(JoinAudit.ACTION_COMPLETED, "COMPLETE");
  }

  // ---------------------------------------------------------------- cancellation, deadline, resources

  /**
   * J15 / T5: the caller cancels while a row is in flight and the shared deadline is crossed at the same moment. The
   * next gate answers the cancellation first, so the plan ends as {@code CANCELLED} and never as a timeout, and the
   * resources that were really taken are still released before the single terminal record.
   */
  @Test void keepsCancellationAboveACrossedDeadline() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    AtomicBoolean cancelled = new AtomicBoolean();
    rightSession.script(cancelAfter(80L, cancelled), build("1"), EOF);

    Throwable thrown = catchThrowable(() -> executor.execute(plan, described(plan), Duration.ofMillis(30), cancelled));

    assertThat(thrown).isInstanceOf(JoinExecuteFailure.class);
    JoinExecuteFailure failure = (JoinExecuteFailure) thrown;
    assertThat(failure.code()).isEqualTo("JOIN_CANCELLED");
    assertThat(failure.state()).isEqualTo(JoinExecuteFailure.State.CANCELLED);
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_BUILD);
    assertThat(failure.facts().scannedBuildRows()).isEqualTo(1);
    assertThat(rightSession.cursor.closes).isEqualTo(1);
    verify(rightLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_CANCELLED, "JOIN_CANCELLED");
  }

  /** A crossed deadline without a cancellation is a timeout, and it is not a budget fact. */
  @Test void refusesACrossedDeadlineAsTimeout() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    JoinDescribeResult evidence = described(plan);

    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(() -> executor.execute(plan, evidence,
        Duration.ofNanos(1), new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_TIMEOUT");
    assertThat(failure.state()).isEqualTo(JoinExecuteFailure.State.FAILED);
    verify(connections, never()).lease(RIGHT_CONNECTION);
    assertThat(rightSession.verifiedOpens).isZero();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_TIMEOUT");
  }

  /** A caller that cancelled before the stage never reaches a lease, a cursor or a row query. */
  @Test void refusesAPreCancelledExecutionWithoutAnyLease() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);

    JoinExecuteFailure failure = (JoinExecuteFailure) catchThrowable(() -> executor.execute(plan, described(plan),
        Duration.ofSeconds(30), new AtomicBoolean(true)));

    assertThat(failure.code()).isEqualTo("JOIN_CANCELLED");
    assertThat(failure.facts().dispatches()).isZero();
    verify(connections, never()).lease(RIGHT_CONNECTION);
    assertOneTerminal(JoinAudit.ACTION_CANCELLED, "JOIN_CANCELLED");
  }

  /** A close failure on an otherwise complete side is an ordinary source failure, with the lease still released. */
  @Test void refusesAnOtherwiseCompleteSideWhoseCursorCloseFails() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.script(build("1"), EOF);
    rightSession.cursor.closeFailure = new IllegalStateException("close blew up");

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.getMessage()).doesNotContain("close blew up");
    assertThat(rightSession.cursor.closes).isEqualTo(1);
    verify(rightLease, times(1)).close();
    verify(connections, never()).lease(LEFT_CONNECTION);
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_SOURCE_FAILED");
  }

  /** A close failure never overwrites the higher-priority stable failure the read already produced. */
  @Test void keepsTheBudgetCodeWhenTheCursorCloseAlsoFails() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 1, 1);
    rightSession.script(build("1"), build("2"), EOF);
    rightSession.cursor.closeFailure = new IllegalStateException("close blew up");

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_BUDGET");
    assertThat(rightSession.cursor.closes).isEqualTo(1);
    verify(rightLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_BUDGET");
  }

  // ---------------------------------------------------------------- capability and shape gates

  /**
   * J25 / J26: a connector that cannot serve the verified cursor fails the plan with its own stable code and zero
   * dispatches, and there is no fallback to {@code openCursor} or {@code read} - both are asserted never to be called.
   */
  @Test void failsClosedWhenTheConnectorRefusesTheVerifiedCursor() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.openFailure = new VerifiedCursorException(VerifiedCursorException.Reason.UNSUPPORTED, false);

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_CURSOR_UNSUPPORTED");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_OPEN);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.facts().side(Side.RIGHT).dispatches()).isZero();
    assertThat(failure.facts().side(Side.RIGHT).rowQueries()).isZero();
    assertThat(rightSession.fallbackOpens).isZero();
    assertThat(rightSession.reads).isZero();
    verify(rightLease, times(1)).close();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_CURSOR_UNSUPPORTED");
  }

  /** A real descriptor mismatch is its own stable code and keeps the real dispatch fact the connector reported. */
  @Test void reportsRealDescriptorDriftAsSchemaDrift() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    rightSession.openFailure = new VerifiedCursorException(VerifiedCursorException.Reason.SCHEMA_DRIFT, true);

    JoinExecuteFailure failure = failure(plan);

    assertThat(failure.code()).isEqualTo("JOIN_SCHEMA_DRIFT");
    assertThat(failure.facts().side(Side.RIGHT).dispatches()).isOne();
    assertThat(failure.facts().side(Side.RIGHT).rowQueries()).isOne();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_SCHEMA_DRIFT");
  }

  /** The defensive capability gate: a non-MySQL frozen side is refused before a lease exists. */
  @Test void refusesANonMysqlSideBeforeAnyLease() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);

    JoinExecuteFailure failure = failure(withRightConnectionType(plan, "HTTP_JSON"));

    assertThat(failure.code()).isEqualTo("JOIN_CURSOR_UNSUPPORTED");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_EXECUTE);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    verify(connections, never()).lease(anyLong());
    assertThat(rightSession.verifiedOpens).isZero();
    assertThat(leftSession.verifiedOpens).isZero();
    assertOneTerminal(JoinAudit.ACTION_FAILED, "JOIN_CURSOR_UNSUPPORTED");
  }

  /** Anything that is not an accepted plan plus its own describe result is refused with zero external calls. */
  @Test void refusesAnythingThatIsNotAnAcceptedPlanAndItsOwnEvidence() throws Exception {
    Plan plan = withBudget(planned(JoinType.INNER, "player_id", 10), 5, 5);
    JoinDescribeResult evidence = described(plan);
    int terminalsBefore = terminals.size();

    assertRefusedShape(() -> executor.execute(null, evidence, Duration.ofSeconds(30), new AtomicBoolean()));
    assertRefusedShape(() -> executor.execute(plan, null, Duration.ofSeconds(30), new AtomicBoolean()));
    assertRefusedShape(() -> executor.execute(withState(plan, "NEW"), evidence, Duration.ofSeconds(30),
        new AtomicBoolean()));
    assertRefusedShape(() -> executor.execute(plan, foreignEvidence(evidence), Duration.ofSeconds(30),
        new AtomicBoolean()));
    verify(connections, never()).lease(anyLong());
    assertThat(terminals).hasSize(terminalsBefore + 4);
  }

  // ---------------------------------------------------------------- fixtures

  private JoinExecuteResult execute(Plan plan) {
    return executor.execute(plan, described(plan), Duration.ofSeconds(30), new AtomicBoolean());
  }

  private JoinDescribeResult describe(Plan plan) {
    return describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());
  }

  /**
   * The describe evidence of this plan with the describe stage's own lease and cursor interactions cleared, so every
   * call-fact assertion below counts the execution stage only and never the inherited metadata calls.
   */
  private JoinDescribeResult described(Plan plan) {
    JoinDescribeResult evidence = describe(plan);
    org.mockito.Mockito.clearInvocations(connections, leftLease, rightLease);
    return evidence;
  }

  private JoinExecuteFailure failure(Plan plan) {
    Throwable thrown = catchThrowable(() -> executor.execute(plan, described(plan), Duration.ofSeconds(30),
        new AtomicBoolean()));
    assertThat(thrown).isInstanceOf(JoinExecuteFailure.class);
    JoinExecuteFailure failure = (JoinExecuteFailure) thrown;
    // A failure response is structurally unable to carry a row: the type exposes no row accessor at all.
    assertThat(Arrays.stream(JoinExecuteFailure.class.getMethods()).map(java.lang.reflect.Method::getName))
        .doesNotContain("rows", "row");
    return failure;
  }

  private void assertRefusedShape(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
    Throwable thrown = catchThrowable(callable);
    assertThat(thrown).isInstanceOf(JoinExecuteFailure.class);
    JoinExecuteFailure failure = (JoinExecuteFailure) thrown;
    assertThat(failure.code()).isEqualTo("JOIN_CONTRACT_MISMATCH");
    assertThat(failure.stage()).isEqualTo(JoinExecuteFailure.STAGE_EXECUTE);
    assertThat(failure.facts().dispatches()).isZero();
  }

  private void assertOneTerminal(String action, String code) {
    assertThat(terminals).containsExactly(action + "/" + code);
  }

  private void registerSides() {
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L);
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L);
  }

  private void side(long question, long dataset, long route, long binding, long connection, String object,
      long datasetVersion) {
    PreviewRequest definition = new PreviewRequest(CTX, List.of("player_id", "name", "tag"), List.of(), List.of(), 20);
    ExecutionStamp saved = new ExecutionStamp(dataset, route, binding, connection, versions(datasetVersion));
    when(questions.snapshot(eq(question), any())).thenReturn(new SavedQuerySnapshot(question, 0L, dataset, 1L,
        definition, saved));
    Resolution resolution = resolution(dataset, route, binding, connection, object, datasetVersion);
    when(routing.resolve(dataset, CTX)).thenReturn(resolution);
    when(planner.prepare(eq(dataset), any())).thenAnswer(call -> prepared(dataset, resolution, definition));
    when(catalog.require(dataset)).thenAnswer(call -> datasetRow(dataset));
    DatasetBinding row = new DatasetBinding();
    row.setId(binding);
    row.setTenantId(1L);
    row.setDatasetId(dataset);
    row.setDataSourceId(connection);
    row.setEnabled(true);
    when(catalog.requireBinding(binding)).thenReturn(row);
    when(catalog.view(row)).thenReturn(resolution.binding());
  }

  /** The plan of the production planner; the zero-data-source property of planning is re-checked here. */
  private Plan planned(JoinType type, String key, int outputLimit) {
    Plan plan = join.plan(new JoinRequest(type, new JoinInputRef(LEFT_QUESTION, 0L, List.of(key)),
        new JoinInputRef(RIGHT_QUESTION, 0L, List.of(key)), outputLimit));
    assertThat(plan.state()).isEqualTo(JoinContract.STATE_PLANNED);
    return plan;
  }

  private void revokeGrant() {
    doThrow(new AccessDeniedException("grant removed")).when(datasetAuthorization).require(anyLong(), any());
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** A scripted in-read action: the row is in flight while the caller cancels and the shared deadline passes. */
  private static Object cancelAfter(long millis, AtomicBoolean cancelled) {
    return (Runnable) () -> {
      sleep(millis);
      cancelled.set(true);
    };
  }

  private static Field text(String name) { return new Field(name, ValueType.STRING, null, false); }

  private DataSource connection(long id) {
    DataSource row = connectionRows.get(id);
    if (row == null) throw new IllegalArgumentException("连接不存在");
    return row;
  }

  private ConnectionSettings settings() {
    return new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "gamedb", "reader", null, false, false, null,
        10);
  }

  private Dataset datasetRow(long dataset) {
    Dataset row = new Dataset();
    row.setId(dataset);
    row.setTenantId(1L);
    row.setGameId(1L);
    row.setKey("ds" + dataset);
    row.setName("Dataset " + dataset);
    return row;
  }

  private DatasetView datasetView(long dataset) {
    return new DatasetView(dataset, 1L, "ds" + dataset, "Dataset " + dataset, DEFAULT_FIELDS,
        dataset == LEFT_DATASET ? 1L : 2L);
  }

  private static Map<String, Long> versions(long datasetVersion) {
    return Map.of("dataset", datasetVersion, "route", 1L, "binding", 1L, "connection", 1L);
  }

  private static List<Filter> enforced() { return List.of(new Filter("server_id", Operator.EQ, "1")); }

  private static Resolution resolution(long dataset, long route, long binding, long connection, String object,
      long datasetVersion) {
    RouteView routeView = new RouteView(route, dataset, binding, "route-" + route, null, 0, true, 1L);
    String prefix = object.startsWith("reward") ? "reward_" : "";
    BindingView bindingView = new BindingView(binding, dataset, connection, "source-" + binding, "gamedb", object,
        List.of(new FieldMapping("player_id", prefix + "player_id"), new FieldMapping("name", prefix + "name"),
            new FieldMapping("tag", prefix + "tag")),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 1L, null);
    return new Resolution("RESOLVED", routeView, bindingView, List.of(), enforced(), versions(datasetVersion));
  }

  private DatasetQueryPlanner.Prepared prepared(long dataset, Resolution resolution, PreviewRequest definition) {
    BindingView binding = resolution.binding();
    ExecutionStamp live = new ExecutionStamp(dataset, resolution.route().id(), binding.id(), binding.dataSourceId(),
        resolution.versions());
    ReadRequest physical = new ReadRequest(binding.namespace(), binding.object(),
        definition.fields().stream().map(field -> physical(binding, field)).toList(),
        new ArrayList<>(resolution.enforcedFilters()), List.of(), definition.limit());
    DatasetView view = datasetView(dataset);
    return new DatasetQueryPlanner.Prepared(view, physical, binding, new PreviewPlan(dataset, view.name(), "MYSQL",
        binding.name(), definition.context(), definition.limit(), 1_000_000, 10, 1, "PREVIEW_ONLY", live, List.of()));
  }

  private static String physical(BindingView binding, String logical) {
    return binding.mapping().stream().filter(mapping -> mapping.logical().equals(logical)).map(FieldMapping::physical)
        .findFirst().orElse(logical);
  }

  /** The same plan with tighter scan caps, so the exact-fit boundaries are reachable in a test. */
  private static Plan withBudget(Plan plan, long buildRows, long probeRows) {
    BudgetSpec spec = plan.budget();
    BudgetSpec tightened = new BudgetSpec(buildRows, spec.buildBytes(), probeRows, spec.probeBytes(),
        spec.outputRows(), spec.outputBytes(), spec.deadlineSeconds());
    return new Plan(plan.joinId(), plan.state(), plan.joinType(), plan.outputLimit(), plan.columns(), tightened,
        plan.left(), plan.right(), plan.auditDigest(), plan.createdAt());
  }

  /** The same plan with both sides' saved preview limits replaced, to prove the side read is bounded by the budget. */
  private static Plan withPreviewLimit(Plan plan, int limit) {
    return new Plan(plan.joinId(), plan.state(), plan.joinType(), plan.outputLimit(), plan.columns(), plan.budget(),
        limited(plan.left(), limit), limited(plan.right(), limit), plan.auditDigest(), plan.createdAt());
  }

  private static SidePlan limited(SidePlan side, int limit) {
    ReadRequest query = side.physicalQuery();
    return copy(side, new ReadRequest(query.namespace(), query.object(), query.fields(), query.filters(),
        query.sort(), limit, query.aggregation(), query.httpPagination(), query.httpOffsetPagination(),
        query.httpCursorPagination()));
  }

  /** The same plan with a side's frozen connector type replaced, for the defensive capability gate. */
  private static Plan withRightConnectionType(Plan plan, String type) {
    SidePlan right = plan.right();
    SidePlan replaced = new SidePlan(right.side(), right.sideStatus(), right.questionId(), right.questionVersion(),
        right.datasetId(), right.gameId(), right.datasetKey(), right.context(), right.routeId(), right.bindingId(),
        right.connectionId(), right.namespace(), right.object(), type, right.timeoutSeconds(), right.dependency(),
        right.policyStamp(), right.projection(), right.keyFields(), right.physicalKeyColumns(), right.fieldMapping(),
        right.userFilters(), right.userSort(), right.enforcedFilters(), right.previewLimit(), right.physicalQuery());
    return new Plan(plan.joinId(), plan.state(), plan.joinType(), plan.outputLimit(), plan.columns(), plan.budget(),
        plan.left(), replaced, plan.auditDigest(), plan.createdAt());
  }

  private static SidePlan copy(SidePlan side, ReadRequest query) {
    return new SidePlan(side.side(), side.sideStatus(), side.questionId(), side.questionVersion(), side.datasetId(),
        side.gameId(), side.datasetKey(), side.context(), side.routeId(), side.bindingId(), side.connectionId(),
        side.namespace(), side.object(), side.connectionType(), side.timeoutSeconds(), side.dependency(),
        side.policyStamp(), side.projection(), side.keyFields(), side.physicalKeyColumns(), side.fieldMapping(),
        side.userFilters(), side.userSort(), side.enforcedFilters(), side.previewLimit(), query);
  }

  private static Plan withState(Plan plan, String state) {
    return new Plan(plan.joinId(), state, plan.joinType(), plan.outputLimit(), plan.columns(), plan.budget(),
        plan.left(), plan.right(), plan.auditDigest(), plan.createdAt());
  }

  /** The same describe facts under a foreign join id, so the evidence provably does not belong to this plan. */
  private static JoinDescribeResult foreignEvidence(JoinDescribeResult evidence) {
    return new JoinDescribeResult("mjoin-foreign", evidence.state(), evidence.left(), evidence.right(),
        evidence.fieldsCalls(), evidence.leaseAttempts(), evidence.rowQueries(), evidence.usedBytes());
  }

  private Map<String, Object> build(String key) { return build(key, "b" + key); }

  private Map<String, Object> build(String key, String name) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("reward_player_id", key);
    row.put("reward_name", name);
    row.put("reward_tag", "t" + key);
    return row;
  }

  private Map<String, Object> probe(String key) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("player_id", key);
    row.put("name", "n" + key);
    row.put("tag", "g" + key);
    return row;
  }

  private static void authenticate(String name, String... authorities) {
    Authentication authentication = new UsernamePasswordAuthenticationToken(name, null,
        Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }

  /**
   * One scripted session: the real {@code fields()} answer, a scripted verified-cursor open and a scripted cursor. It
   * also counts every fallback entry, so a test can assert that this slice never degrades to {@code openCursor} or
   * {@code read}, and it emulates the connector's own contract of running the caller's guard before the row query and of
   * rethrowing a guard refusal untouched with the open's typed zero-dispatch fact attached.
   */
  private static final class ScriptedSession implements DataConnector.Session {
    private final List<Field> columns;
    private final List<Object> script = new ArrayList<>();
    private final ScriptedCursor cursor = new ScriptedCursor();
    private RuntimeException openFailure;
    private Runnable refuseGuardBeforeDispatch;
    private Runnable onClose;
    private boolean confirmsCompleteRead = true;
    private int fieldsCalls;
    private int verifiedOpens;
    private int fallbackOpens;
    private int reads;
    private ReadRequest lastRequest;

    ScriptedSession(List<Field> columns) { this.columns = columns; }

    void script(Object... entries) {
      script.clear();
      script.addAll(Arrays.asList(entries));
      cursor.onClose = () -> {
      };
    }

    @Override public List<Field> fields(String namespace, String object) {
      fieldsCalls++;
      return columns;
    }

    @Override
    public QueryCursor openVerifiedCursor(ReadRequest request, List<Field> compileMetadata,
        List<Field> expectedResultFields, Runnable guard) {
      verifiedOpens++;
      lastRequest = request;
      if (refuseGuardBeforeDispatch != null) {
        Runnable change = refuseGuardBeforeDispatch;
        refuseGuardBeforeDispatch = null;
        change.run();
        try {
          guard.run();
        } catch (RuntimeException refusal) {
          // Exactly what the accepted connector does: the guard's own exception, with the open's zero-dispatch fact.
          refusal.addSuppressed(new VerifiedCursorException(VerifiedCursorException.Reason.OPEN_FAILED, false));
          throw refusal;
        }
        throw new AssertionError("the guard must refuse");
      }
      if (openFailure != null) throw openFailure;
      Runnable closeHook = onClose == null ? () -> { } : onClose;
      cursor.load(script, confirmsCompleteRead, closeHook);
      return cursor;
    }

    @Override public QueryCursor openCursor(ReadRequest request) { fallbackOpens++; return cursor; }

    @Override public QueryCursor openCursor(ReadRequest request, Runnable guard) { fallbackOpens++; return cursor; }

    @Override public ReadResult read(ReadRequest request) { reads++; throw new UnsupportedOperationException(); }

    @Override public Probe probe() { throw new UnsupportedOperationException(); }

    @Override public List<DataObject> objects() { throw new UnsupportedOperationException(); }

    @Override public void close() { }
  }

  /** One scripted cursor: rows, the EOF marker, source failures at an exact position, and a close failure. */
  private static final class ScriptedCursor implements QueryCursor {
    private final List<Object> script = new ArrayList<>();
    private Runnable onClose = () -> {
    };
    private RuntimeException closeFailure;
    private boolean confirms = true;
    private int index;
    private int nextCalls;
    private int closes;

    void load(List<Object> entries, boolean completeRead, Runnable closeHook) {
      script.clear();
      script.addAll(entries);
      index = 0;
      confirms = completeRead;
      onClose = closeHook;
    }

    @Override public List<Field> fields() { return List.of(); }

    @Override public String consistency() { return "test"; }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> next() throws Exception {
      nextCalls++;
      while (index < script.size()) {
        Object entry = script.get(index++);
        if (entry == EOF) return null;
        if (entry instanceof RuntimeException failure) throw failure;
        if (entry instanceof Runnable action) {
          action.run();
          continue;
        }
        return (Map<String, Object>) entry;
      }
      return null;
    }

    @Override public boolean confirmsCompleteRead() { return confirms; }

    @Override
    public void close() throws Exception {
      closes++;
      onClose.run();
      if (closeFailure != null) throw closeFailure;
    }
  }
}
