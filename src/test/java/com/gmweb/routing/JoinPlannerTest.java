package com.gmweb.routing;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.DataSource;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.SavedQuerySnapshot;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinPlan.FrozenVersions;
import com.gmweb.routing.JoinPlan.OutputColumn;
import com.gmweb.routing.JoinPlan.Plan;
import com.gmweb.routing.JoinRejection.Code;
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
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Contract of the bounded-join plan build (H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1, design R3 §1/§5/§7). Only the
 * storage and connector ports are mocked; the planner and every contract decision are the production ones, and no
 * refusal may reach an external data source.
 */
class JoinPlannerTest {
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
  private DataConnector connector;
  private final Map<Long, DataSource> connectionRows = new LinkedHashMap<>();
  private final Map<Long, ConnectorType> connectionTypes = new LinkedHashMap<>();
  private final Map<Long, List<Field>> datasetFields = new LinkedHashMap<>();

  @BeforeEach void setUp() {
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
    connector = mock(DataConnector.class);
    when(connector.capability())
        .thenReturn(new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, true, true, "mysql"));
    when(connectors.require(ConnectorType.MYSQL)).thenReturn(connector);
    when(connections.require(anyLong())).thenAnswer(call -> connection(call.getArgument(0)));
    when(connections.settings(any(DataSource.class)))
        .thenAnswer(call -> settings((DataSource) call.getArgument(0)));
    when(fields.resource(anyLong())).thenAnswer(call -> "dataset:" + call.getArgument(0));
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new Decision(true, false, null, null));
    when(results.datasetPolicyStamp(any(DatasetView.class)))
        .thenAnswer(call -> "policy-" + ((DatasetView) call.getArgument(0)).id());
    for (long id : List.of(LEFT_CONNECTION, RIGHT_CONNECTION)) {
      DataSource row = mock(DataSource.class);
      when(row.getId()).thenReturn(id);
      when(row.isEnabled()).thenReturn(true);
      when(row.getConfigVersion()).thenReturn(1L);
      connectionRows.put(id, row);
      connectionTypes.put(id, ConnectorType.MYSQL);
    }
    for (long dataset : List.of(LEFT_DATASET, RIGHT_DATASET)) datasetFields.put(dataset, DEFAULT_FIELDS);
    authenticate("operator", "query:read");
  }

  @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

  // ---------------------------------------------------------------- P1: accepted plans

  @Test void plansTwoMysqlInnerSidesAndFreezesIdentityColumnsAndStamps() throws Exception {
    accepted();

    JoinPlan.Plan plan = join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 50));

    assertThat(plan.state()).isEqualTo(JoinContract.STATE_PLANNED);
    assertThat(plan.joinType()).isEqualTo(JoinType.INNER);
    assertThat(plan.side(Side.LEFT).sideStatus()).isEqualTo(JoinContract.SIDE_STATUS_NOT_RUN);
    assertThat(plan.side(Side.RIGHT).sideStatus()).isEqualTo(JoinContract.SIDE_STATUS_NOT_RUN);
    assertThat(plan.columns()).extracting(OutputColumn::identity)
        .containsExactly("player_id", "name", "right.player_id", "right.name");
    assertThat(plan.columns()).extracting(OutputColumn::side)
        .containsExactly(Side.LEFT, Side.LEFT, Side.RIGHT, Side.RIGHT);
    assertThat(plan.columns()).extracting(OutputColumn::physicalName)
        .containsExactly("player_id", "name", "reward_player_id", "reward_name");
    assertThat(plan.side(Side.LEFT).questionId()).isEqualTo(LEFT_QUESTION);
    assertThat(plan.side(Side.LEFT).questionVersion()).isZero();
    assertThat(plan.side(Side.LEFT).datasetId()).isEqualTo(LEFT_DATASET);
    assertThat(plan.side(Side.LEFT).context()).isEqualTo(CTX);
    assertThat(plan.side(Side.LEFT).object()).isEqualTo("player");
    assertThat(plan.side(Side.LEFT).routeId()).isEqualTo(LEFT_ROUTE);
    assertThat(plan.side(Side.LEFT).dependency().versions())
        .isEqualTo(new FrozenVersions(1L, 1L, 1L, 1L));
    assertThat(plan.side(Side.LEFT).policyStamp()).isEqualTo("policy-7");
    assertThat(plan.side(Side.LEFT).dependency().connectionId()).isEqualTo(LEFT_CONNECTION);
    assertThat(plan.side(Side.LEFT).dependency().connectionEnabled()).isTrue();
    assertThat(plan.side(Side.LEFT).connectionType()).isEqualTo("MYSQL");
    assertThat(plan.side(Side.LEFT).projection()).containsExactly("player_id", "name");
    assertThat(plan.side(Side.LEFT).keyFields()).containsExactly("player_id");
    assertThat(plan.side(Side.LEFT).physicalKeyColumns()).containsExactly("player_id");
    assertThat(plan.side(Side.LEFT).fieldMapping()).containsEntry("name", "name");
    assertThat(plan.side(Side.RIGHT).dependency().versions().dataset()).isEqualTo(2L);
    assertThat(plan.side(Side.RIGHT).fieldMapping()).containsEntry("name", "reward_name");
    assertThat(plan.budget().outputRows()).isEqualTo(50L);
    assertThat(plan.budget().buildRows()).isEqualTo(1_000L);
    assertThat(plan.budget().probeRows()).isEqualTo(10_000L);
    assertThat(plan.budget().deadlineSeconds()).isEqualTo(10);
    assertThat(plan.auditDigest()).hasSize(64).isEqualTo(JoinPlan.digestOf(JoinPlan.canonicalDigestText(plan)));
    assertThat(plan.auditDigest()).doesNotContain("gamedb", "player", "reward", "SELECT");
    verifyNoInteractions(audit);
    assertNoExternalCall();
  }

  /** A composite key keeps the request's per-side order, and the hard output ceiling is echoed exactly. */
  @Test void keepsCompositeKeyOrderAndTheOutputLimitBoundaries() {
    accepted(List.of("player_id", "name", "tag"), List.of("name", "tag", "player_id"));

    Plan plan = join.plan(request(JoinType.LEFT, List.of("tag", "player_id", "name"),
        List.of("name", "tag", "player_id"), 1));

    assertThat(plan.side(Side.LEFT).keyFields()).containsExactly("tag", "player_id", "name");
    assertThat(plan.side(Side.LEFT).physicalKeyColumns()).containsExactly("tag", "player_id", "name");
    assertThat(plan.side(Side.RIGHT).keyFields()).containsExactly("name", "tag", "player_id");
    assertThat(plan.budget().outputRows()).isOne();
    assertThat(plan.columns()).extracting(OutputColumn::identity)
        .containsExactly("player_id", "name", "tag", "right.name", "right.tag", "right.player_id");
    assertThat(join.plan(request(JoinType.INNER, List.of("tag"), List.of("tag"), 200)).budget().outputRows())
        .isEqualTo(200L);
  }

  /** The saved preview limit is frozen as stored and is not the join input cap (design §3.4). */
  @Test void savedPreviewLimitStaysFrozenAndSeparateFromTheInputBudgets() {
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L, definition(20), enforced());
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L, definition(200),
        enforced());

    Plan plan = join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 7));

    assertThat(plan.side(Side.LEFT).previewLimit()).isEqualTo(20);
    assertThat(plan.side(Side.LEFT).physicalQuery().limit()).isEqualTo(20);
    assertThat(plan.side(Side.RIGHT).previewLimit()).isEqualTo(200);
    assertThat(plan.budget().probeRows()).isEqualTo(10_000L);
    assertThat(plan.budget().buildRows()).isEqualTo(1_000L);
    assertThat(plan.budget().outputRows()).isEqualTo(7L);
  }

  // ---------------------------------------------------------------- P2: request shape

  @Test void refusesEveryIllegalRequestShapeBeforeAnyLookup() {
    List<JoinRequest> invalid = Arrays.asList(
        null,
        new JoinRequest(null, reference(LEFT_QUESTION, 0L, "player_id"), reference(RIGHT_QUESTION, 0L, "player_id"), 10),
        new JoinRequest(JoinType.INNER, null, reference(RIGHT_QUESTION, 0L, "player_id"), 10),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, 0L, "player_id"), null, 10),
        new JoinRequest(JoinType.INNER, new JoinInputRef(null, 0L, List.of("player_id")),
            reference(RIGHT_QUESTION, 0L, "player_id"), 10),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, null, "player_id"),
            reference(RIGHT_QUESTION, 0L, "player_id"), 10),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, -1L, "player_id"),
            reference(RIGHT_QUESTION, 0L, "player_id"), 10),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, 0L), reference(RIGHT_QUESTION, 0L, "player_id"), 10),
        new JoinRequest(JoinType.INNER, new JoinInputRef(LEFT_QUESTION, 0L, List.of()),
            reference(RIGHT_QUESTION, 0L), 10),
        new JoinRequest(JoinType.INNER, new JoinInputRef(LEFT_QUESTION, 0L, List.of("a", "b", "c", "d")),
            reference(RIGHT_QUESTION, 0L, "a", "b", "c", "d"), 10),
        new JoinRequest(JoinType.INNER, new JoinInputRef(LEFT_QUESTION, 0L, Arrays.asList("a", null)),
            reference(RIGHT_QUESTION, 0L, "a", "b"), 10),
        new JoinRequest(JoinType.INNER, new JoinInputRef(LEFT_QUESTION, 0L, List.of("a", " ")),
            reference(RIGHT_QUESTION, 0L, "a", "b"), 10),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, 0L, "player_id"),
            reference(RIGHT_QUESTION, 0L, "player_id", "name"), 10),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, 0L, "player_id"),
            reference(RIGHT_QUESTION, 0L, "player_id"), 0),
        new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, 0L, "player_id"),
            reference(RIGHT_QUESTION, 0L, "player_id"), 201));
    for (JoinRequest request : invalid) assertRejected(request, Code.REQUEST_INVALID, null);
    verifyNoInteractions(questions, routing, datasetAuthorization, planner);
    verify(audit, times(invalid.size())).rejected(any(), any());
  }

  /** A version of {@code 0} is the legal first save; only a missing or negative version is a shape failure. */
  @Test void versionZeroIsLegalAndAMissingVersionIsNot() {
    accepted();

    assertThat(join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10))
        .side(Side.LEFT).questionVersion()).isZero();
    assertRejected(new JoinRequest(JoinType.INNER, reference(LEFT_QUESTION, null, "player_id"),
        reference(RIGHT_QUESTION, 0L, "player_id"), 10), Code.REQUEST_INVALID, null);
  }

  @Test void entryRequiresQueryReadBeforeAnyQuestionRow() {
    doThrow(new AccessDeniedException("缺少权限")).when(authorization).require(any(Authentication.class),
        eq("query:read"));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.FORBIDDEN, null);

    verifyNoInteractions(questions, routing, datasetAuthorization, planner, connections);
  }

  @Test void unauthenticatedCallerIsForbidden() {
    SecurityContextHolder.clearContext();

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.FORBIDDEN, null);

    verifyNoInteractions(questions, routing, datasetAuthorization);
  }

  /** Neither a missing nor an unreadable question may disclose existence, name, definition or physical target. */
  @Test void missingAndUnreadableQuestionsAreRefusedWithoutLeaking() {
    when(questions.snapshot(eq(LEFT_QUESTION), eq(0L))).thenThrow(new IllegalArgumentException("查询不存在"));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.NOT_FOUND, Side.LEFT);

    when(questions.snapshot(eq(LEFT_QUESTION), eq(0L)))
        .thenThrow(new AccessDeniedException("没有访问此查询的权限"));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.FORBIDDEN, Side.LEFT);

    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L, definition(20),
        enforced());
    when(questions.snapshot(eq(RIGHT_QUESTION), eq(0L)))
        .thenThrow(new AccessDeniedException("没有访问此查询的权限"));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.FORBIDDEN,
        Side.RIGHT);

    verifyNoInteractions(routing, planner, connections, connectors);
    verify(audit, times(3)).rejected(any(), any());
  }

  // ---------------------------------------------------------------- P3: version, stamp and authorization

  @Test void aChangedSavedRowVersionIsARebindRefusal() {
    accepted();
    when(questions.snapshot(eq(RIGHT_QUESTION), eq(0L)))
        .thenThrow(new IllegalStateException("保存的查询已被修改，请刷新后重试"));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.REBINDED,
        Side.RIGHT);

    verifyNoInteractions(planner, connections);
  }

  /** Identity drift and each of the four version dimensions are refused instead of silently re-binding. */
  @Test void everyIdentityAndVersionDimensionDriftIsRefused() throws Exception {
    accepted();
    for (ExecutionStamp saved : driftedStamps()) {
      when(questions.snapshot(eq(LEFT_QUESTION), eq(0L))).thenReturn(snapshot(LEFT_QUESTION, saved, definition(20)));
      assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.REBINDED, Side.LEFT);
    }
    assertNoExternalCall();
  }

  /** A missing, partial or row-mismatched saved stamp can never slip through the null-tolerant equality check. */
  @Test void anEmptyOrCorruptSavedStampIsRefusedBeforeAnyResolution() {
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L, definition(20),
        enforced());
    List<ExecutionStamp> unusable = Arrays.asList(null,
        new ExecutionStamp(0L, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L)),
        new ExecutionStamp(LEFT_DATASET, 0L, LEFT_BINDING, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L)),
        new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, null),
        new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION,
            Map.of("dataset", 1L, "route", 1L)),
        new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION,
            Map.of("dataset", 1L, "route", 1L, "binding", 1L)),
        new ExecutionStamp(LEFT_DATASET + 5L, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L)));

    for (ExecutionStamp saved : unusable) {
      when(questions.snapshot(eq(LEFT_QUESTION), eq(0L))).thenReturn(snapshot(LEFT_QUESTION, saved, definition(20)));
      assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.REBINDED, Side.LEFT);
    }
    verifyNoInteractions(routing, planner, connections, datasetAuthorization);
  }

  /** A saved stamp that names a source which no longer exists is a missing range, not a silent re-bind. */
  @Test void aSavedStampPointingAtADeletedSourceIsNotFound() {
    accepted();
    when(questions.snapshot(eq(LEFT_QUESTION), eq(0L))).thenReturn(snapshot(LEFT_QUESTION,
        new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, 999L, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L)), definition(20)));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.NOT_FOUND, Side.LEFT);
  }

  @Test void aMissingGrantOnEitherSideIsForbidden() {
    accepted();
    doThrow(new AccessDeniedException("当前账号没有此数据集和所选范围的读取授权"))
        .when(datasetAuthorization).require(eq(RIGHT_DATASET), any());

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.FORBIDDEN,
        Side.RIGHT);

    verifyNoInteractions(planner, connections, connectors);
  }

  @Test void anUnresolvableRangeIsNotFoundAndAnAmbiguousWinnerIsAmbiguous() {
    accepted();
    when(routing.resolve(LEFT_DATASET, CTX))
        .thenReturn(new Resolution("NO_MATCH", null, null, List.of(), List.of(), Map.of("dataset", 1L)));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.NOT_FOUND, Side.LEFT);

    doThrow(new IllegalStateException("路由存在歧义，已阻止读取")).when(routing).resolve(LEFT_DATASET, CTX);
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.AMBIGUOUS, Side.LEFT);

    doThrow(new IllegalArgumentException("该共享数据绑定要求选择范围")).when(routing).resolve(LEFT_DATASET, CTX);
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.NOT_FOUND, Side.LEFT);
    verifyNoInteractions(planner, connectors);
  }

  /** A stored definition the shared contract can no longer compile is a contract mismatch, not a forbidden caller. */
  @Test void aStoredDefinitionTheSharedPlannerRefusesIsAContractMismatch() {
    accepted();
    when(planner.prepare(eq(LEFT_DATASET), any())).thenThrow(new IllegalArgumentException("查询字段不能重复"));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CONTRACT_MISMATCH, Side.LEFT);
  }

  /** An aggregate saved input is out of this slice's scope; its aggregation is never removed to fake a detail read. */
  @Test void anAggregatedSavedInputIsRefusedStatically() {
    accepted();
    when(questions.snapshot(eq(LEFT_QUESTION), eq(0L))).thenReturn(snapshot(LEFT_QUESTION,
        new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L)),
        new PreviewRequest(CTX, List.of("name"), List.of(), List.of(), 20, new Aggregation(List.of("name"),
            List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null))))));

    assertRejected(request(JoinType.INNER, List.of("name"), List.of("player_id"), 10), Code.CONTRACT_MISMATCH,
        Side.LEFT);

    verifyNoInteractions(routing, planner, datasetAuthorization, connections);
  }

  // ---------------------------------------------------------------- P4: key references, policy and types

  @Test void aKeyOutsideTheSavedProjectionIsARequestRefusal() {
    accepted();

    assertRejected(request(JoinType.INNER, List.of("missing"), List.of("player_id"), 10), Code.REQUEST_INVALID,
        Side.LEFT);
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("missing"), 10), Code.REQUEST_INVALID,
        Side.RIGHT);
    verifyNoInteractions(routing, planner, connections);
  }

  /** Every key of every position of both sides must be viewable, searchable and unmasked (J30/J31/J32). */
  @Test void keyPolicyIsCheckedPerPositionAndPerSide() {
    accepted(List.of("player_id", "name", "tag"), List.of("player_id", "name", "tag"));
    List<String> keys = List.of("player_id", "name", "tag");

    assertThat(join.plan(request(JoinType.INNER, keys, keys, 10)).columns()).hasSize(6);

    doThrow(new AccessDeniedException("没有筛选或排序字段的权限: name")).when(fields)
        .require(eq(LEFT_DATASET), any(), any(), any(), any());
    assertRejected(request(JoinType.INNER, keys, keys, 10), Code.CONTRACT_MISMATCH, Side.LEFT);

    reset(fields);
    when(fields.resource(anyLong())).thenAnswer(call -> "dataset:" + call.getArgument(0));
    doThrow(new AccessDeniedException("没有筛选或排序字段的权限: name")).when(fields)
        .require(eq(RIGHT_DATASET), any(), any(), any(), any());
    assertRejected(request(JoinType.INNER, keys, keys, 10), Code.CONTRACT_MISMATCH, Side.RIGHT);

    when(policies.decide(eq("dataset:7"), eq("tag"), eq(Action.VIEW)))
        .thenReturn(new Decision(true, true, "ACCOUNT", "Policy PII"));
    assertRejected(request(JoinType.INNER, keys, keys, 10), Code.CONTRACT_MISMATCH, Side.LEFT);

    reset(policies);
    reset(fields);
    when(fields.resource(anyLong())).thenAnswer(call -> "dataset:" + call.getArgument(0));
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new Decision(true, false, null, null));
    when(policies.decide(eq("dataset:8"), eq("name"), eq(Action.VIEW)))
        .thenReturn(new Decision(false, false, null, "Missing permission"));
    assertRejected(request(JoinType.INNER, keys, keys, 10), Code.CONTRACT_MISMATCH, Side.RIGHT);
  }

  /** The shared gate receives the key fields as extra searched fields on both sides, once per planning attempt. */
  @Test void theSharedFieldGateIsCalledWithTheKeyFieldsOfBothSides() {
    accepted();

    join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10));

    verify(fields).require(eq(LEFT_DATASET), eq(List.of("player_id", "name")), eq(List.of()), eq(List.of()),
        eq(List.of("player_id")));
    verify(fields).require(eq(RIGHT_DATASET), eq(List.of("player_id", "name")), eq(List.of()), eq(List.of()),
        eq(List.of("player_id")));
  }

  /**
   * Static, connection-free per-position type admission (design R3 §1.3 static段, J6): the comparison object is the
   * logical {@code ValueType} of the registered key field. Same admitted category plans; a cross-category pair and
   * any category outside the six are refused. A missing physical descriptor is a legal legacy channel, not float
   * evidence, so DECIMAL keys with or without descriptors - and with different {@code (p,s)} - plan here and leave
   * the physical段 to describe time.
   */
  @Test void keyTypesAreAdmittedPerPositionWithoutAnyConnection() throws Exception {
    accepted();
    datasetFields.put(LEFT_DATASET, List.of(new Field("player_id", ValueType.INTEGER, null, false)));
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.STRING, null, false)));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CONTRACT_MISMATCH, Side.LEFT);

    // A category outside the admitted six can never prove exact key equality (ARRAY, OBJECT, UNKNOWN).
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.OBJECT, null, true)));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CONTRACT_MISMATCH, Side.RIGHT);

    // Numbers, calendar instants and text stay separate: no runtime conversion may make them match.
    datasetFields.put(LEFT_DATASET, List.of(new Field("player_id", ValueType.DECIMAL, null, false)));
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.INTEGER, null, false)));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CONTRACT_MISMATCH, Side.LEFT);

    datasetFields.put(LEFT_DATASET, List.of(new Field("player_id", ValueType.DATE, null, false)));
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.DATETIME, null, false)));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CONTRACT_MISMATCH, Side.LEFT);

    datasetFields.put(LEFT_DATASET, List.of(new Field("player_id", ValueType.DECIMAL, null, false)));
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.STRING, null, false)));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CONTRACT_MISMATCH, Side.LEFT);

    // A legacy or not-yet-described DECIMAL key is still logical DECIMAL evidence: the missing descriptor is not
    // read as FLOAT/REAL/DOUBLE and never refuses the plan here.
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.DECIMAL, null, false)));
    Plan bothUndescribed = join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10));
    assertThat(bothUndescribed.state()).isEqualTo(JoinContract.STATE_PLANNED);

    // One described, one legacy: still the same logical category, so the plan is issued without any external call.
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.DECIMAL, "DECIMAL(10,2)", false)));
    assertThat(join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10)).state())
        .isEqualTo(JoinContract.STATE_PLANNED);

    // Differing physical descriptors are not judged at planning time either: the precision evidence belongs to
    // describe, and nothing here may claim the pair was verified.
    datasetFields.put(LEFT_DATASET, List.of(new Field("player_id", ValueType.DECIMAL, "DECIMAL(10,2)", false)));
    datasetFields.put(RIGHT_DATASET, List.of(new Field("player_id", ValueType.DECIMAL, "DECIMAL(20,4)", false)));
    assertThat(join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10)).state())
        .isEqualTo(JoinContract.STATE_PLANNED);

    assertNoExternalCall();
  }

  /** Fixed output identities: right columns are prefixed, collisions are refused, legal names are kept (J23/J24/J9). */
  @Test void outputColumnIdentitiesAreFixedAndCollisionsAreRefused() {
    accepted(List.of("right.name", "player_id"), List.of("name", "player_id"));
    datasetFields.put(LEFT_DATASET, List.of(new Field("right.name", ValueType.STRING, null, false),
        new Field("player_id", ValueType.STRING, null, false)));
    datasetFields.put(RIGHT_DATASET, List.of(new Field("name", ValueType.STRING, null, false),
        new Field("player_id", ValueType.STRING, null, false)));

    assertRejected(request(JoinType.INNER, List.of("right.name"), List.of("name"), 10), Code.COLUMN_COLLISION,
        Side.RIGHT);

    // The right side without the colliding name is a legal combination (J24).
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L,
        definition(List.of("player_id")), enforced());

    assertThat(join.plan(request(JoinType.INNER, List.of("right.name"), List.of("player_id"), 10)).columns())
        .extracting(OutputColumn::identity).containsExactly("right.name", "player_id", "right.player_id");
  }

  /** The ordinary same-name case is legal: left keeps the name, right carries the prefix. */
  @Test void sameNamedColumnsOnBothSidesAreKept() {
    accepted(List.of("name"), List.of("name"));

    assertThat(join.plan(request(JoinType.INNER, List.of("name"), List.of("name"), 10)).columns())
        .extracting(OutputColumn::identity).containsExactly("name", "right.name");
  }

  /** Only a registered MySQL source may enter the join; no other type is admitted and nothing is opened (J25). */
  @Test void aNonMysqlSideIsRefusedWithZeroExternalCallsAndNoFallback() throws Exception {
    accepted();
    connectionTypes.put(RIGHT_CONNECTION, ConnectorType.HTTP_JSON);

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CURSOR_UNSUPPORTED, Side.RIGHT);

    assertNoExternalCall();
  }

  @Test void aDisabledConnectionOrAnUnregisteredConnectorTypeIsRefused() throws Exception {
    accepted();
    when(connectionRows.get(LEFT_CONNECTION).isEnabled()).thenReturn(false);

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10), Code.NOT_FOUND,
        Side.LEFT);

    when(connectionRows.get(LEFT_CONNECTION).isEnabled()).thenReturn(true);
    when(connectors.require(ConnectorType.MYSQL)).thenThrow(new IllegalArgumentException("该连接器未安装"));
    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.CURSOR_UNSUPPORTED, Side.LEFT);
    assertNoExternalCall();
  }

  // ---------------------------------------------------------------- P5: normalised source identity

  @Test void identicalNormalisedSourcesAreRefusedWhileDifferentEnforcedScopesStayLegal() throws Exception {
    accepted();
    List<Filter> enforced = List.of(new Filter("server_id", Operator.EQ, "1"), new Filter("lang", Operator.EQ, "zh"));
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L, definition(20), enforced);
    // The same connection, namespace, object and conditions in a different order are still one and the same source.
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, LEFT_CONNECTION, "player", 2L, definition(20),
        List.of(new Filter("lang", Operator.EQ, "zh"), new Filter("server_id", Operator.EQ, "1")));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.DUPLICATE_SOURCE, Side.RIGHT);

    // The same object under a different enforced scope stays legal.
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, LEFT_CONNECTION, "player", 2L, definition(20),
        List.of(new Filter("server_id", Operator.EQ, "2")));

    assertThat(join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10))).isNotNull();
    assertNoExternalCall();
  }

  @Test void aNormalisedSourceKeyCannotBeForgedBySeparatorsOrInShapes() throws Exception {
    accepted();
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L, definition(20),
        List.of(new Filter("a", Operator.EQ, "1, b|EQ|2")));
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L, definition(20),
        List.of(new Filter("a", Operator.EQ, "1"), new Filter("b", Operator.EQ, "2")));

    assertThat(join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10))).isNotNull();

    // An IN list whose text looks like another condition is not the same source.
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L, definition(20),
        List.of(new Filter("tag", Operator.IN, List.of("a, b"))));
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L, definition(20),
        List.of(new Filter("tag", Operator.IN, List.of("a", "b"))));

    assertThat(join.plan(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10))).isNotNull();

    // Candidate order inside one IN list is irrelevant for the identity.
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L, definition(20),
        List.of(new Filter("tag", Operator.IN, List.of("a", "b"))));
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, LEFT_CONNECTION, "player", 2L, definition(20),
        List.of(new Filter("tag", Operator.IN, List.of("b", "a"))));

    assertRejected(request(JoinType.INNER, List.of("player_id"), List.of("player_id"), 10),
        Code.DUPLICATE_SOURCE, Side.RIGHT);
    assertNoExternalCall();
  }

  // ---------------------------------------------------------------- P5: deep freeze of the plan

  /**
   * Every caller-owned value - the request's key list, the saved definition's own lists, the resolution's enforced
   * conditions and their nested {@code IN} candidates - is copied deeply, and no value reachable from the plan can be
   * written back.
   */
  @Test void planIsDeeplyFrozenAgainstLaterMutationOfEveryCallerOwnedValue() {
    accepted();
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L,
        definition(List.of("player_id", "tag")), enforced());
    List<Object> callerCandidates = new ArrayList<>(List.of("zh", "en"));
    List<Object> enforcedCandidates = new ArrayList<>(List.of("1", "2"));
    List<String> projection = new ArrayList<>(List.of("player_id", "tag"));
    PreviewRequest definition = new PreviewRequest(CTX, projection,
        new ArrayList<>(List.of(new Filter("tag", Operator.IN, callerCandidates))), new ArrayList<>(), 20);
    List<Filter> enforced = new ArrayList<>(List.of(new Filter("server_id", Operator.IN, enforcedCandidates)));
    Resolution resolution = resolution(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", enforced, 1L);
    when(questions.snapshot(eq(LEFT_QUESTION), eq(0L))).thenReturn(new SavedQuerySnapshot(LEFT_QUESTION, 0L,
        LEFT_DATASET, 1L, definition,
        new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L))));
    when(routing.resolve(LEFT_DATASET, CTX)).thenReturn(resolution);
    when(planner.prepare(eq(LEFT_DATASET), any())).thenAnswer(call -> prepared(LEFT_DATASET, resolution,
        call.getArgument(1)));

    Plan plan = join.plan(request(JoinType.INNER, List.of("tag"), List.of("tag"), 10));

    callerCandidates.set(0, "mutated");
    callerCandidates.add("extra");
    enforcedCandidates.set(0, "mutated");
    enforcedCandidates.clear();
    projection.add("injected");

    assertThat(plan.side(Side.LEFT).projection()).containsExactly("player_id", "tag");
    assertThat(plan.side(Side.LEFT).userFilters())
        .containsExactly(new Filter("tag", Operator.IN, List.of("zh", "en")));
    assertThat(plan.side(Side.LEFT).enforcedFilters())
        .containsExactly(new Filter("server_id", Operator.IN, List.of("1", "2")));
    assertThat(plan.side(Side.LEFT).physicalQuery().filters())
        .containsExactly(new Filter("server_id", Operator.IN, List.of("1", "2")),
            new Filter("tag", Operator.IN, List.of("zh", "en")));
    assertThatThrownBy(() -> writeBack(plan.side(Side.LEFT).enforcedFilters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> writeBack(plan.side(Side.LEFT).userFilters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> writeBack(plan.side(Side.LEFT).physicalQuery().filters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> plan.side(Side.LEFT).projection().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> plan.columns().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> plan.side(Side.LEFT).fieldMapping().put("x", "y"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  /** Attempts to write back into a frozen nested filter value; the plan's copy must refuse it. */
  @SuppressWarnings("unchecked")
  private static void writeBack(Object value) { ((List<Object>) value).add("write-back"); }

  // ---------------------------------------------------------------- fixtures

  /** Two accepted, self-consistent sides over two MySQL sources. */
  private void accepted() { accepted(List.of("player_id", "name"), List.of("player_id", "name")); }

  private void accepted(List<String> leftProjection, List<String> rightProjection) {
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L,
        definition(leftProjection), enforced());
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L,
        definition(rightProjection), enforced());
  }

  /** Registers one complete side: readable snapshot, saved stamp, live resolution and the compiled query. */
  private void side(long question, long dataset, long route, long binding, long connection, String object,
      long datasetVersion, PreviewRequest definition, List<Filter> enforced) {
    ExecutionStamp saved = new ExecutionStamp(dataset, route, binding, connection,
        versions(datasetVersion, 1L, 1L, 1L));
    when(questions.snapshot(eq(question), any())).thenReturn(snapshot(question, saved, definition));
    Resolution resolution = resolution(dataset, route, binding, connection, object, enforced, datasetVersion);
    when(routing.resolve(dataset, CTX)).thenReturn(resolution);
    when(planner.prepare(eq(dataset), any())).thenAnswer(call -> prepared(dataset, resolution,
        call.getArgument(1)));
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

  private List<ExecutionStamp> driftedStamps() {
    List<ExecutionStamp> drifted = new ArrayList<>();
    drifted.add(new ExecutionStamp(LEFT_DATASET, 999L, LEFT_BINDING, LEFT_CONNECTION, versions(1L, 1L, 1L, 1L)));
    for (String dimension : List.of("dataset", "route", "binding", "connection")) {
      Map<String, Long> versions = new LinkedHashMap<>(versions(1L, 1L, 1L, 1L));
      versions.put(dimension, 9L);
      drifted.add(new ExecutionStamp(LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, versions));
    }
    return drifted;
  }

  private DataSource connection(long id) {
    DataSource row = connectionRows.get(id);
    if (row == null) throw new IllegalArgumentException("连接不存在");
    return row;
  }

  private ConnectionSettings settings(DataSource source) {
    return new ConnectionSettings(connectionTypes.get(source.getId()), "localhost", 3306, "gamedb", "reader", null,
        false, false, null, 10);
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
    return new DatasetView(dataset, 1L, "ds" + dataset, "Dataset " + dataset, datasetFields.get(dataset), 1L);
  }

  private static List<Filter> enforced() { return List.of(new Filter("server_id", Operator.EQ, "1")); }

  private static PreviewRequest definition(List<String> projection) {
    return new PreviewRequest(CTX, projection, List.of(), List.of(), 20);
  }

  private static PreviewRequest definition(int limit) { return definition(limit, List.of("player_id")); }

  private static PreviewRequest definition(int limit, List<String> projection) {
    return new PreviewRequest(CTX, projection, List.of(), List.of(), limit);
  }

  private static SavedQuerySnapshot snapshot(long question, ExecutionStamp saved, PreviewRequest definition) {
    return new SavedQuerySnapshot(question, 0L, question == LEFT_QUESTION ? LEFT_DATASET : RIGHT_DATASET, 1L,
        definition, saved);
  }

  private static Map<String, Long> versions(long dataset, long route, long binding, long connection) {
    return Map.of("dataset", dataset, "route", route, "binding", binding, "connection", connection);
  }

  private static Resolution resolution(long dataset, long route, long binding, long connection, String object,
      List<Filter> enforced, long datasetVersion) {
    RouteView routeView = new RouteView(route, dataset, binding, "route-" + route, null, 0, true, 1L);
    String prefix = object.startsWith("reward") ? "reward_" : "";
    BindingView bindingView = new BindingView(binding, dataset, connection, "source-" + binding, "gamedb", object,
        List.of(new FieldMapping("player_id", prefix + "player_id"), new FieldMapping("name", prefix + "name"),
            new FieldMapping("tag", prefix + "tag"), new FieldMapping("right.name", prefix + "right_name")),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 1L, null);
    return new Resolution("RESOLVED", routeView, bindingView, List.of(), enforced,
        versions(datasetVersion, 1L, 1L, 1L));
  }

  private DatasetQueryPlanner.Prepared prepared(long dataset, Resolution resolution, PreviewRequest definition) {
    BindingView binding = resolution.binding();
    List<Filter> predicates = new ArrayList<>(resolution.enforcedFilters());
    definition.filters().forEach(filter -> predicates.add(
        new Filter(physical(binding, filter.field()), filter.operator(), filter.value())));
    ExecutionStamp live = new ExecutionStamp(dataset, resolution.route().id(), binding.id(), binding.dataSourceId(),
        resolution.versions());
    ReadRequest physical = new ReadRequest(binding.namespace(), binding.object(),
        definition.fields().stream().map(field -> physical(binding, field)).toList(), predicates, List.of(),
        definition.limit());
    DatasetView view = datasetView(dataset);
    return new DatasetQueryPlanner.Prepared(view, physical, binding, new PreviewPlan(dataset, view.name(), "MYSQL",
        binding.name(), definition.context(), definition.limit(), 1_000_000, 10, predicates.size(), "PREVIEW_ONLY",
        live, List.of()));
  }

  /** The physical column of one logical field, taken from the resolved binding registration. */
  private static String physical(BindingView binding, String logical) {
    return binding.mapping().stream().filter(mapping -> mapping.logical().equals(logical))
        .map(FieldMapping::physical).findFirst().orElse(logical);
  }

  private static JoinInputRef reference(long question, Long version, String... keys) {
    return new JoinInputRef(question, version, List.of(keys));
  }

  private static JoinRequest request(JoinType type, List<String> leftKeys, List<String> rightKeys, int outputLimit) {
    return new JoinRequest(type, reference(LEFT_QUESTION, 0L, leftKeys.toArray(String[]::new)),
        reference(RIGHT_QUESTION, 0L, rightKeys.toArray(String[]::new)), outputLimit);
  }

  private void assertRejected(JoinRequest request, Code code, Side side) {
    assertThatThrownBy(() -> join.plan(request)).satisfies(thrown -> {
      assertThat(thrown).isInstanceOf(JoinRejection.class);
      JoinRejection rejection = (JoinRejection) thrown;
      assertThat(rejection.code()).isEqualTo(code.code());
      assertThat(rejection.getMessage()).isEqualTo(code.message());
      assertThat(rejection.failedSide()).isEqualTo(side);
      assertThat(rejection.failedSideText()).isEqualTo(side == null ? JoinRejection.NO_SIDE : side.name());
      assertThat(rejection.joinId()).isNotBlank();
      assertThat(rejection.getMessage()).doesNotContain("gamedb", "player", "reward", "SELECT", "password",
          String.valueOf(LEFT_QUESTION), String.valueOf(RIGHT_QUESTION));
    });
  }

  /** Planning opens no session, takes no lease and dispatches nothing. */
  private void assertNoExternalCall() throws Exception {
    verify(connector, never()).open(any(), any(), anyLong());
    verify(connector, never()).capability();
    verify(connections, never()).lease(anyLong());
    verify(connections, never()).requireEnabled(anyLong());
  }

  private static void authenticate(String name, String... authorities) {
    Authentication authentication = new UsernamePasswordAuthenticationToken(name, null,
        Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }
}
