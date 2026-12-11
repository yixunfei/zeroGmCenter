package com.gmweb.routing;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.DataSource;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.SavedQuerySnapshot;
import com.gmweb.routing.JoinContract.JoinInputRef;
import com.gmweb.routing.JoinContract.JoinRequest;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.JoinContract.Side;
import com.gmweb.routing.JoinDescribeFailure.State;
import com.gmweb.routing.JoinDescribeResult.KeyEvidence;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Contract of the bounded-join describe stage (H06-BOUNDED-JOIN-DESCRIBE-IMPLEMENTATION R1, design R3 §1.3 物理段 / §3.1 /
 * §3.2 / §3.4 / §5.1 / §5.2 / §5.4).
 *
 * <p>Only the storage and connector ports are mocked; the plan, the dependency review, the type admission and every
 * decision are the production ones. The plan handed to the stage is always the one the accepted planner built, so this
 * class also proves that a direct plan call stays free of any data-source call and that the stage consumes the frozen
 * plan instead of re-planning it from a request.</p>
 */
class JoinDescriberTest {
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
  private static final Instant MOMENT = Instant.parse("2026-10-04T04:00:00Z");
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
  private JoinPlanner join;
  private JoinDescriber describer;
  private ConnectorSessions.Lease leftLease;
  private ConnectorSessions.Lease rightLease;
  private DataConnector.Session leftSession;
  private DataConnector.Session rightSession;
  private final Map<Long, DataSource> connectionRows = new LinkedHashMap<>();
  private final Map<Long, AtomicLong> configVersions = new LinkedHashMap<>();
  private final Map<Long, List<Field>> datasetFields = new LinkedHashMap<>();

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
    join = new JoinPlanner(authorization, questions, datasetAuthorization, catalog, routing, planner, fields,
        policies, results, connections, connectors, mock(JoinAudit.class));
    describer = new JoinDescriber(catalog, routing, results, connections, datasetAuthorization, authorization);
    leftLease = mock(ConnectorSessions.Lease.class);
    rightLease = mock(ConnectorSessions.Lease.class);
    leftSession = mock(DataConnector.Session.class);
    rightSession = mock(DataConnector.Session.class);
    when(leftLease.session()).thenReturn(leftSession);
    when(rightLease.session()).thenReturn(rightSession);
    DataConnector connector = mock(DataConnector.class);
    when(connector.capability())
        .thenReturn(new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, true, true, "mysql"));
    when(connectors.require(ConnectorType.MYSQL)).thenReturn(connector);
    when(connections.require(anyLong())).thenAnswer(call -> connection(call.getArgument(0)));
    when(connections.settings(any(DataSource.class)))
        .thenAnswer(call -> settings((DataSource) call.getArgument(0)));
    when(connections.lease(LEFT_CONNECTION)).thenReturn(leftLease);
    when(connections.lease(RIGHT_CONNECTION)).thenReturn(rightLease);
    when(fields.resource(anyLong())).thenAnswer(call -> "dataset:" + call.getArgument(0));
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new Decision(true, false, null, null));
    when(results.datasetPolicyStamp(any(DatasetView.class)))
        .thenAnswer(call -> "policy-" + ((DatasetView) call.getArgument(0)).id());
    when(catalog.view(any(Dataset.class)))
        .thenAnswer(call -> datasetView(((Dataset) call.getArgument(0)).getId()));
    for (long id : List.of(LEFT_CONNECTION, RIGHT_CONNECTION)) {
      DataSource row = mock(DataSource.class);
      when(row.getId()).thenReturn(id);
      when(row.isEnabled()).thenReturn(true);
      when(row.getConfigVersion()).thenAnswer(call -> configVersions.get(id).get());
      connectionRows.put(id, row);
      configVersions.put(id, new AtomicLong(1L));
    }
    for (long dataset : List.of(LEFT_DATASET, RIGHT_DATASET)) datasetFields.put(dataset, DEFAULT_FIELDS);
    describeLeft(text("player_id"), text("name"), text("tag"), text("server_id"));
    describeRight(text("reward_player_id"), text("reward_name"), text("reward_tag"), text("server_id"));
    authenticate("operator", "query:read");
  }

  @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

  // ---------------------------------------------------------------- accepted physical evidence

  /** Both sides described from one real call each: the frozen key evidence is complete and no row cursor is opened. */
  @Test void describesBothSidesWithOneFieldsCallEachAndOpensNoRowQuery() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeResult result = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(result.joinId()).isEqualTo(plan.joinId());
    assertThat(result.state()).isEqualTo(JoinDescribeResult.STATE_DESCRIBING);
    assertThat(result.fieldsCalls()).isEqualTo(2);
    assertThat(result.leaseAttempts()).isEqualTo(2);
    assertThat(result.rowQueries()).isZero();
    assertThat(result.usedBytes()).isPositive();
    assertThat(result.left().sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(result.left().fieldsCalls()).isOne();
    assertThat(result.left().leaseAttempts()).isOne();
    assertThat(result.left().rowQueries()).isZero();
    assertThat(result.left().describedColumns()).isEqualTo(4);
    assertThat(result.left().connectionVersion()).isEqualTo(1L);
    assertThat(result.left().describedAt()).isNotNull();
    KeyEvidence key = result.left().keyAt(0);
    assertThat(key.position()).isZero();
    assertThat(key.logicalName()).isEqualTo("player_id");
    assertThat(key.physicalName()).isEqualTo("player_id");
    assertThat(key.logicalType()).isEqualTo(ValueType.STRING);
    assertThat(key.physicalType()).isEqualTo(ValueType.STRING);
    assertThat(key.nativeType()).isNull();
    assertThat(key.nullable()).isFalse();
    assertThat(key.resultColumn()).isTrue();
    assertThat(result.right().keyAt(0).logicalName()).isEqualTo("player_id");
    assertThat(result.right().keyAt(0).physicalName()).isEqualTo("reward_player_id");
    assertThrownByImmutability(result);
    verify(leftSession).fields("gamedb", "player");
    verify(rightSession).fields("gamedb", "reward");
    verify(leftLease).close();
    verify(rightLease).close();
    assertNoRowAccess();
  }

  /** A composite key keeps the request's per-side order, and each position is compared on its own column. */
  @Test void keepsCompositeKeyOrderAndComparesEachPositionSeparately() throws Exception {
    Plan plan = planned(JoinType.LEFT, List.of("tag", "player_id", "name"), List.of("name", "tag", "player_id"), 5);

    JoinDescribeResult result = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(result.left().keys()).extracting(KeyEvidence::logicalName)
        .containsExactly("tag", "player_id", "name");
    assertThat(result.right().keys()).extracting(KeyEvidence::logicalName)
        .containsExactly("name", "tag", "player_id");
    assertThat(result.left().keys()).extracting(KeyEvidence::physicalName)
        .containsExactly("tag", "player_id", "name");
    assertThat(result.right().keys()).extracting(KeyEvidence::physicalName)
        .containsExactly("reward_name", "reward_tag", "reward_player_id");
    assertThat(result.left().keys()).extracting(KeyEvidence::position).containsExactly(0, 1, 2);
    assertThat(result.right().keys()).extracting(KeyEvidence::position).containsExactly(0, 1, 2);
    assertNoRowAccess();
  }

  /**
   * H06-PLAN-STATIC-TYPE-EVIDENCE-01, first counter-example: the registered descriptor is {@code null} on both sides -
   * the legal legacy channel - and the two identical {@code DECIMAL(10,2)} evidence columns are what admits the pair.
   */
  @Test void admitsTwoDecimalKeysWithIdenticalPrecisionAndScale() throws Exception {
    register(ValueType.DECIMAL);
    describeLeft(decimal("player_id", "DECIMAL(10,2)"), text("name"), text("tag"), text("server_id"));
    describeRight(decimal("reward_player_id", "DECIMAL(10,2)"), text("reward_name"), text("reward_tag"), text("server_id"));
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeResult result = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(result.left().keyAt(0).logicalType()).isEqualTo(ValueType.DECIMAL);
    assertThat(result.left().keyAt(0).physicalType()).isEqualTo(ValueType.DECIMAL);
    assertThat(result.left().keyAt(0).nativeType()).isEqualTo("DECIMAL(10,2)");
    assertThat(result.right().keyAt(0).nativeType()).isEqualTo("DECIMAL(10,2)");
    assertThat(result.fieldsCalls()).isEqualTo(2);
    assertNoRowAccess();
  }

  /** Two legacy signed INTEGER keys share the null channel; two unsigned keys share the unsigned channel. */
  @Test void admitsTwoSignedIntegerKeysAndTwoUnsignedIntegerKeys() throws Exception {
    register(ValueType.INTEGER);
    describeLeft(integer("player_id", null), text("name"), text("tag"), text("server_id"));
    describeRight(integer("reward_player_id", null), text("reward_name"), text("reward_tag"), text("server_id"));
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeResult signed = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(signed.left().keyAt(0).logicalType()).isEqualTo(ValueType.INTEGER);
    assertThat(signed.left().keyAt(0).nativeType()).isNull();
    assertThat(signed.right().keyAt(0).nativeType()).isNull();

    describeLeft(integer("player_id", "BIGINT UNSIGNED"), text("name"), text("tag"), text("server_id"));
    describeRight(integer("reward_player_id", "BIGINT UNSIGNED"), text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeResult unsigned = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(unsigned.left().keyAt(0).nativeType()).isEqualTo("BIGINT UNSIGNED");
    assertThat(unsigned.right().keyAt(0).nativeType()).isEqualTo("BIGINT UNSIGNED");
    assertNoRowAccess();
  }

  // ---------------------------------------------------------------- refused physical evidence

  /**
   * A null descriptor on a logical DECIMAL column is exactly how a binary float reaches this stage, so it is refused on
   * the side that reported it - after that side's real {@code fields} call and with no row query.
   */
  @Test void refusesADecimalKeyWithoutAStrictDescriptorOnTheSideThatReportedIt() throws Exception {
    register(ValueType.DECIMAL);
    describeLeft(decimal("player_id", "DECIMAL(10,2)"), text("name"), text("tag"), text("server_id"));
    describeRight(decimal("reward_player_id", null), text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeFailure failure = failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.leaseAttempts()).isEqualTo(2);
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_FAILED);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isOne();
    assertThat(failure.side(Side.RIGHT).rowQueries()).isZero();
    verify(rightLease).close();
    assertNoRowAccess();
  }

  /** Both sides reporting the logical DECIMAL channel without a descriptor is refused on the first side that did. */
  @Test void refusesTwoUndescribedDecimalKeysOnTheFirstSideThatReportedThem() throws Exception {
    register(ValueType.DECIMAL);
    describeLeft(decimal("player_id", null), text("name"), text("tag"), text("server_id"));
    describeRight(decimal("reward_player_id", null), text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeFailure failure = failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.LEFT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.leaseAttempts()).isEqualTo(1);
    assertThat(failure.side(Side.LEFT).fieldsCalls()).isOne();
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinContract.SIDE_STATUS_NOT_RUN);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isZero();
    verify(connections, never()).lease(RIGHT_CONNECTION);
    verifyNoInteractions(rightSession);
  }

  /** A malformed descriptor is not a DECIMAL descriptor; the admission never parses a loose shape into one. */
  @Test void refusesAMalformedDecimalDescriptor() throws Exception {
    register(ValueType.DECIMAL);
    describeLeft(decimal("player_id", "DECIMAL(10,2)"), text("name"), text("tag"), text("server_id"));
    describeRight(decimal("reward_player_id", "DECIMAL(10, 2)"), text("reward_name"), text("reward_tag"), text("server_id"));

    assertContractMismatch(failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean())), Side.RIGHT);
  }

  /** Same category, different precision: refused by the cross-side admission with both sides' facts kept. */
  @Test void refusesTwoDecimalKeysWithDifferentPrecisionOrScale() throws Exception {
    register(ValueType.DECIMAL);
    describeLeft(decimal("player_id", "DECIMAL(10,2)"), text("name"), text("tag"), text("server_id"));
    describeRight(decimal("reward_player_id", "DECIMAL(20,4)"), text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeFailure failure = failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(failure.rowQueries()).isZero();
    assertNoRowAccess();
  }

  /** One signed and one unsigned INTEGER key never share a channel, even though the logical category matches. */
  @Test void refusesAMixedSignedAndUnsignedIntegerKeyPair() throws Exception {
    register(ValueType.INTEGER);
    describeLeft(integer("player_id", null), text("name"), text("tag"), text("server_id"));
    describeRight(integer("reward_player_id", "BIGINT UNSIGNED"), text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeFailure failure = failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
  }

  /** A key column the evidence does not contain is missing evidence, refused on the side that lacked it. */
  @Test void refusesAKeyColumnTheEvidenceDoesNotContain() throws Exception {
    describeRight(text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeFailure failure = failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.side(Side.RIGHT).describedColumns()).isZero();
    assertThat(failure.side(Side.LEFT).keys()).hasSize(1);
  }

  /**
   * The key column exists in the evidence and is compiled as a predicate of that side, but it is not part of the actual
   * SELECT output, so the join could never carry a key value. The same key inside the projection is the accepted
   * control of {@link #describesBothSidesWithOneFieldsCallEachAndOpensNoRowQuery()}.
   */
  @Test void refusesAKeyThatOnlyExistsAmongPredicateColumns() throws Exception {
    Plan predicateOnly = withRightQuery(planned(JoinType.INNER, "player_id", 20),
        new ReadRequest("gamedb", "reward", List.of("reward_name"),
            List.of(new Filter("server_id", Operator.EQ, "1"), new Filter("reward_player_id", Operator.EQ, "7")),
            List.of(), 20));

    JoinDescribeFailure failure = failure(() -> describer.describe(predicateOnly, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
  }

  /**
   * H06-DESCRIBE-RESULT-COLUMN-01 的修复反例：已接受的保存查询投影键（合法 STRING），另按一个仅排序列排序，该列在
   * {@code fields()} 证据中以逻辑 DECIMAL 且无描述符出现（二进制浮点通道的外观）。排序列是编译所需列但不是 SELECT
   * 输出列，只加入 compile 集合：describe 不因该列失败，该列不出现在任何键或结果列证据中，两侧仍各一次
   * {@code fields}、零行查询。
   */
  @Test void admitsASortOnlyColumnWithoutTheResultColumnGate() throws Exception {
    Plan plan = withRightQuery(planned(JoinType.INNER, "player_id", 20),
        new ReadRequest("gamedb", "reward", List.of("reward_player_id", "reward_name", "reward_tag"),
            List.of(new Filter("server_id", Operator.EQ, "1")), List.of(new Sort("reward_score", false)), 20));
    describeRight(text("reward_player_id"), text("reward_name"), text("reward_tag"),
        decimal("reward_score", null), text("server_id"));

    JoinDescribeResult result = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(result.state()).isEqualTo(JoinDescribeResult.STATE_DESCRIBING);
    assertThat(result.fieldsCalls()).isEqualTo(2);
    assertThat(result.rowQueries()).isZero();
    assertThat(result.left().fieldsCalls()).isOne();
    assertThat(result.right().fieldsCalls()).isOne();
    assertThat(result.right().describedColumns()).isEqualTo(5);
    assertThat(result.left().keys()).extracting(KeyEvidence::physicalName).containsExactly("player_id");
    assertThat(result.right().keys()).extracting(KeyEvidence::physicalName).containsExactly("reward_player_id");
    assertThat(result.right().keys()).extracting(KeyEvidence::resultColumn).containsOnly(true);
    assertThat(result.right().keys()).extracting(KeyEvidence::physicalName).doesNotContain("reward_score");
    verify(leftSession, times(1)).fields("gamedb", "player");
    verify(rightSession, times(1)).fields("gamedb", "reward");
    verify(leftLease).close();
    verify(rightLease).close();
    assertNoRowAccess();
  }

  /**
   * 谓词独有列对照（语义不变）：冻结 filters 中未被投影的列只加入 compile 集合——存在且逻辑类型非空即通过，不触发
   * 结果列专属的 DECIMAL 严格描述符门禁、不参与跨侧比较；同一逻辑 DECIMAL 无描述符通道作为谓词列可接受。若该列
   * 从证据中缺失，仍按 CONTRACT_MISMATCH 拒绝（存在性检查不变）。
   */
  @Test void keepsThePredicateOnlyColumnExistenceAndTypeChecksWithoutTheResultColumnGate() throws Exception {
    Plan plan = withRightQuery(planned(JoinType.INNER, "player_id", 20),
        new ReadRequest("gamedb", "reward", List.of("reward_player_id", "reward_name", "reward_tag"),
            List.of(new Filter("server_id", Operator.EQ, "1"), new Filter("reward_score", Operator.EQ, "1.5")),
            List.of(), 20));
    describeRight(text("reward_player_id"), text("reward_name"), text("reward_tag"),
        decimal("reward_score", null), text("server_id"));

    JoinDescribeResult result = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(result.state()).isEqualTo(JoinDescribeResult.STATE_DESCRIBING);
    assertThat(result.fieldsCalls()).isEqualTo(2);
    assertThat(result.rowQueries()).isZero();
    assertThat(result.right().keys()).extracting(KeyEvidence::physicalName).containsExactly("reward_player_id");
    assertThat(result.right().keys()).extracting(KeyEvidence::physicalName).doesNotContain("reward_score");
    verify(leftSession, times(1)).fields("gamedb", "player");
    verify(rightSession, times(1)).fields("gamedb", "reward");
    verify(leftLease).close();
    verify(rightLease).close();
    assertNoRowAccess();

    describeRight(text("reward_player_id"), text("reward_name"), text("reward_tag"), text("server_id"));

    JoinDescribeFailure missing =
        failure(() -> describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(missing, Side.RIGHT);
    assertThat(missing.fieldsCalls()).isEqualTo(2);
    assertThat(missing.leaseAttempts()).isEqualTo(2);
    assertThat(missing.rowQueries()).isZero();
    verify(rightSession, times(2)).fields("gamedb", "reward");
    verify(rightLease, times(2)).close();
    assertNoRowAccess();
  }

  /**
   * 修复不放宽真实结果列：冻结查询实际 SELECT 的列（{@code ReadRequest.fields}）以逻辑 DECIMAL 且无描述符上报时，
   * 仍按该侧真实 {@code fields} 调用后拒绝、零行查询，状态为 RIGHT FAILED、LEFT 已描述。
   */
  @Test void refusesARealResultDecimalColumnWithoutAStrictDescriptor() throws Exception {
    Plan plan = withRightQuery(planned(JoinType.INNER, "player_id", 20),
        new ReadRequest("gamedb", "reward", List.of("reward_player_id", "reward_name", "reward_tag", "reward_score"),
            List.of(new Filter("server_id", Operator.EQ, "1")), List.of(), 20));
    describeRight(text("reward_player_id"), text("reward_name"), text("reward_tag"),
        decimal("reward_score", null), text("server_id"));

    JoinDescribeFailure failure =
        failure(() -> describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.leaseAttempts()).isEqualTo(2);
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_FAILED);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isOne();
    assertThat(failure.rowQueries()).isZero();
    verify(rightLease).close();
    assertNoRowAccess();
  }

  /** A key repeated at two positions claims one physical column twice: ambiguous, not a composite key. */
  @Test void refusesARepeatedKeyFieldAsAmbiguousKeyEvidence() {
    Plan plan = planned(JoinType.INNER, List.of("player_id", "player_id"), List.of("player_id", "player_id"), 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(failure, Side.LEFT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
  }

  /** A key the evidence reports with another logical type than the version-verified registration is refused. */
  @Test void refusesAKeyWhoseEvidenceTypeContradictsTheRegistration() throws Exception {
    describeLeft(integer("player_id", null), text("name"), text("tag"), text("server_id"));

    assertContractMismatch(failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean())), Side.LEFT);
  }

  /** Ambiguous evidence: the same physical name twice in one describe answer cannot address a key column. */
  @Test void refusesDuplicatePhysicalColumnNamesInTheEvidence() throws Exception {
    describeLeft(text("player_id"), text("player_id"), text("name"), text("tag"), text("server_id"));

    assertContractMismatch(failure(() -> describer.describe(planned(JoinType.INNER, "player_id", 20),
        Duration.ofSeconds(30), new AtomicBoolean())), Side.LEFT);
  }

  /** An ordinary {@code fields} failure is the stage's own contract refusal, never a silent second attempt. */
  @Test void refusesAnOrdinaryFieldsFailureOnTheSecondSideWithTheFirstSideAlreadyClosed() throws Exception {
    when(rightSession.fields("gamedb", "reward")).thenThrow(new IllegalStateException("driver refused metadata"));
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertContractMismatch(failure, Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.leaseAttempts()).isEqualTo(2);
    assertThat(failure.rowQueries()).isZero();
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_FAILED);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isOne();
    verify(rightSession, times(1)).fields("gamedb", "reward");
    InOrder order = inOrder(leftLease, rightSession);
    order.verify(leftLease).close();
    order.verify(rightSession).fields("gamedb", "reward");
    assertThat(failure.getMessage()).doesNotContain("driver refused metadata", "reward_player_id");
  }

  // ---------------------------------------------------------------- dependency facts

  /** A revocation found before the call keeps that side's zero fields fact and the already closed first side. */
  @Test void refusesARevokedSideBeforeItsFieldsCall() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);
    doThrow(new AccessDeniedException("grant removed")).when(datasetAuthorization).require(RIGHT_DATASET, CTX);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_REVOKED");
    assertThat(failure.state()).isEqualTo(State.FAILED);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.leaseAttempts()).isEqualTo(1);
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_DESCRIBED);
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_FAILED);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isZero();
    verify(connections, never()).lease(RIGHT_CONNECTION);
    verifyNoInteractions(rightSession);
    verify(leftLease).close();
  }

  /** A re-bound connection version found before the call is a drift with that side's zero fields fact. */
  @Test void refusesAReboundConnectionVersionBeforeTheFieldsCall() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);
    configVersions.get(RIGHT_CONNECTION).set(2L);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.state()).isEqualTo(State.FAILED);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isZero();
    verifyNoInteractions(rightSession);
  }

  /** A field-policy change found before the call is a drift, never a silent re-application of the new policy. */
  @Test void refusesAChangedPolicyStampBeforeTheFieldsCall() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);
    when(results.datasetPolicyStamp(datasetView(RIGHT_DATASET))).thenReturn("policy-changed");

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isZero();
  }

  /** A drift that happens while the metadata call is in flight keeps the one attempt it really made. */
  @Test void keepsTheFieldsAttemptWhenTheDependencyDriftsInsideTheCall() throws Exception {
    when(rightSession.fields("gamedb", "reward")).thenAnswer(call -> {
      configVersions.get(RIGHT_CONNECTION).set(2L);
      return List.of(text("reward_player_id"), text("reward_name"), text("reward_tag"), text("server_id"));
    });
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_REBINDED");
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(2);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isOne();
    assertThat(failure.rowQueries()).isZero();
    verify(rightLease).close();
  }

  /** An unavailable repository is an ordinary source failure, never a revocation or a drift it never showed. */
  @Test void refusesAnUnavailableRepositoryAsSourceFailed() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);
    when(connections.require(RIGHT_CONNECTION)).thenThrow(new IllegalStateException("connection service down"));

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.state()).isEqualTo(State.FAILED);
    assertThat(failure.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.side(Side.RIGHT).fieldsCalls()).isZero();
    assertThat(failure.getMessage()).doesNotContain("connection service down");
  }

  /** A refused lease is this side's ordinary source failure with its real lease attempt. */
  @Test void refusesALeaseThatCannotBeAcquired() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);
    when(connections.lease(LEFT_CONNECTION)).thenThrow(new IllegalStateException("pool exhausted"));

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
    assertThat(failure.leaseAttempts()).isEqualTo(1);
    assertThat(failure.fieldsCalls()).isZero();
    verifyNoInteractions(leftSession, rightSession);
  }

  // ---------------------------------------------------------------- deadline, cancellation and budget

  /** A caller that cancelled before the stage never reaches a lease or a metadata call. */
  @Test void refusesAPreCancelledCallWithoutAnyLeaseOrFieldsCall() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean(true)));

    assertThat(failure.code()).isEqualTo("JOIN_CANCELLED");
    assertThat(failure.state()).isEqualTo(State.CANCELLED);
    assertThat(failure.fieldsCalls()).isZero();
    assertThat(failure.leaseAttempts()).isZero();
    verify(connections, never()).lease(anyLong());
    verifyNoInteractions(leftSession, rightSession);
  }

  /** A cancellation that arrives while the metadata call is in flight keeps the attempt and closes the lease. */
  @Test void keepsTheFieldsAttemptWhenTheCallerCancelsInsideTheCall() throws Exception {
    AtomicBoolean cancelled = new AtomicBoolean();
    when(leftSession.fields("gamedb", "player")).thenAnswer(call -> {
      cancelled.set(true);
      return List.of(text("player_id"), text("name"), text("tag"), text("server_id"));
    });
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30), cancelled));

    assertThat(failure.code()).isEqualTo("JOIN_CANCELLED");
    assertThat(failure.state()).isEqualTo(State.CANCELLED);
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.side(Side.LEFT).sideStatus()).isEqualTo(JoinDescribeResult.SIDE_CANCELLED);
    assertThat(failure.side(Side.LEFT).fieldsCalls()).isOne();
    assertThat(failure.side(Side.RIGHT).sideStatus()).isEqualTo(JoinContract.SIDE_STATUS_NOT_RUN);
    verify(leftLease).close();
    verify(connections, never()).lease(RIGHT_CONNECTION);
  }

  /** A crossed shared deadline is a timeout; a cancellation overlapping it keeps the higher priority. */
  @Test void refusesACrossedDeadlineAndKeepsCancellationAboveIt() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure timeout = failure(() -> describer.describe(plan, Duration.ofNanos(1), new AtomicBoolean()));

    assertThat(timeout.code()).isEqualTo("JOIN_TIMEOUT");
    assertThat(timeout.state()).isEqualTo(State.FAILED);
    assertThat(timeout.fieldsCalls()).isZero();
    assertThat(timeout.leaseAttempts()).isZero();
    verifyNoInteractions(leftSession, rightSession);

    JoinDescribeFailure cancelled = failure(() -> describer.describe(plan, Duration.ofNanos(1),
        new AtomicBoolean(true)));

    assertThat(cancelled.code()).isEqualTo("JOIN_CANCELLED");
    assertThat(cancelled.state()).isEqualTo(State.CANCELLED);
  }

  /**
   * The metadata byte boundary on this evidence's own bytes: exactly the pool admits with the same charged amount, one
   * byte less fails after both real calls, and a pool too small for the first side fails with that side's single attempt
   * and the untouched second side.
   */
  @Test void admitsExactlyTheMetadataBytePoolAndRefusesOneByteMore() throws Exception {
    describer.describeAt(() -> MOMENT);
    Plan plan = planned(JoinType.INNER, "player_id", 20);
    int used = describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean()).usedBytes();

    JoinDescribeResult exact = describer.describe(plan, Duration.ofSeconds(30), used, new AtomicBoolean());

    assertThat(exact.usedBytes()).isEqualTo(used);
    assertThat(exact.fieldsCalls()).isEqualTo(2);

    JoinDescribeFailure overflow = failure(() -> describer.describe(plan, Duration.ofSeconds(30), used - 1,
        new AtomicBoolean()));

    assertThat(overflow.code()).isEqualTo("JOIN_BUDGET");
    assertThat(overflow.state()).isEqualTo(State.FAILED);
    assertThat(overflow.failedSide()).isEqualTo(Side.RIGHT);
    assertThat(overflow.fieldsCalls()).isEqualTo(2);
    assertThat(overflow.rowQueries()).isZero();

    JoinDescribeFailure first = failure(() -> describer.describe(plan, Duration.ofSeconds(30), 1, new AtomicBoolean()));

    assertThat(first.code()).isEqualTo("JOIN_BUDGET");
    assertThat(first.failedSide()).isEqualTo(Side.LEFT);
    assertThat(first.fieldsCalls()).isEqualTo(1);
    assertThat(first.side(Side.RIGHT).fieldsCalls()).isZero();
    // Three of the four runs reached the second side; the pool-too-small run stopped after the first side's charge.
    verify(connections, times(4)).lease(LEFT_CONNECTION);
    verify(connections, times(3)).lease(RIGHT_CONNECTION);
  }

  // ---------------------------------------------------------------- resources and stage boundaries

  /** A close failure never overwrites the higher-priority stable failure the body already produced. */
  @Test void keepsTheStableFailureWhenTheLeaseCloseAlsoFails() throws Exception {
    doThrow(new IllegalStateException("close blew up")).when(leftLease).close();
    when(leftSession.fields("gamedb", "player")).thenThrow(new IllegalStateException("driver refused metadata"));
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertContractMismatch(failure, Side.LEFT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.getMessage()).doesNotContain("close blew up", "driver refused metadata");
    verify(connections, never()).lease(RIGHT_CONNECTION);
  }

  /** A close failure on an otherwise complete side is an ordinary source failure with the fixed message. */
  @Test void refusesAnOtherwiseCompleteSideWhoseLeaseCloseFails() throws Exception {
    doThrow(new IllegalStateException("close blew up")).when(leftLease).close();
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertThat(failure.code()).isEqualTo("JOIN_SOURCE_FAILED");
    assertThat(failure.state()).isEqualTo(State.FAILED);
    assertThat(failure.failedSide()).isEqualTo(Side.LEFT);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
    assertThat(failure.side(Side.LEFT).fieldsCalls()).isOne();
    assertThat(failure.getMessage()).doesNotContain("close blew up");
  }

  /** Cancellation still outranks a failing close: one code, one terminal state, no driver detail. */
  @Test void keepsCancellationWhenTheLeaseCloseAlsoFails() throws Exception {
    AtomicBoolean cancelled = new AtomicBoolean();
    doThrow(new IllegalStateException("close blew up")).when(leftLease).close();
    when(leftSession.fields("gamedb", "player")).thenAnswer(call -> {
      cancelled.set(true);
      return List.of(text("player_id"), text("name"), text("tag"), text("server_id"));
    });
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    JoinDescribeFailure failure = failure(() -> describer.describe(plan, Duration.ofSeconds(30), cancelled));

    assertThat(failure.code()).isEqualTo("JOIN_CANCELLED");
    assertThat(failure.state()).isEqualTo(State.CANCELLED);
    assertThat(failure.fieldsCalls()).isEqualTo(1);
  }

  /** Anything that never was an accepted plan is refused before a repository read, a lease or a metadata call. */
  @Test void refusesAnythingThatIsNotAnAcceptedPlanWithoutAnyExternalCall() {
    JoinDescribeFailure missing = failure(() -> describer.describe(null, Duration.ofSeconds(30), new AtomicBoolean()));

    assertContractMismatch(missing, null);
    assertThat(missing.joinId()).isEmpty();
    assertThat(missing.fieldsCalls()).isZero();

    Plan plan = planned(JoinType.INNER, "player_id", 20);
    JoinDescribeFailure notPlanned = failure(() -> describer.describe(withState(plan, "NEW"), Duration.ofSeconds(30),
        new AtomicBoolean()));

    assertContractMismatch(notPlanned, null);
    assertThat(notPlanned.joinId()).isEqualTo(plan.joinId());
    assertThat(notPlanned.fieldsCalls()).isZero();
    verify(connections, never()).lease(anyLong());
    verifyNoInteractions(leftSession, rightSession);
  }

  /** Planning alone stays free of every data-source call; only the describe stage spends one lease and call per side. */
  @Test void aDirectPlanCallStillTouchesNoSessionLeaseOrCursor() throws Exception {
    Plan plan = planned(JoinType.INNER, "player_id", 20);

    assertThat(plan.state()).isEqualTo(JoinContract.STATE_PLANNED);
    verify(connections, never()).lease(anyLong());
    verifyNoInteractions(leftSession, rightSession);

    describer.describe(plan, Duration.ofSeconds(30), new AtomicBoolean());

    verify(connections, times(2)).lease(anyLong());
    verify(leftSession, times(1)).fields("gamedb", "player");
    verify(rightSession, times(1)).fields("gamedb", "reward");
  }

  // ---------------------------------------------------------------- fixtures

  /** An accepted plan of the production planner; the zero-data-source property of planning is re-checked here. */
  private Plan planned(JoinType type, String key, int outputLimit) {
    return planned(type, List.of(key), List.of(key), outputLimit);
  }

  private Plan planned(JoinType type, List<String> leftKeys, List<String> rightKeys, int outputLimit) {
    side(LEFT_QUESTION, LEFT_DATASET, LEFT_ROUTE, LEFT_BINDING, LEFT_CONNECTION, "player", 1L,
        definition(List.of("player_id", "name", "tag")));
    side(RIGHT_QUESTION, RIGHT_DATASET, RIGHT_ROUTE, RIGHT_BINDING, RIGHT_CONNECTION, "reward", 2L,
        definition(List.of("player_id", "name", "tag")));
    Plan plan = join.plan(new JoinRequest(type, new JoinInputRef(LEFT_QUESTION, 0L, leftKeys),
        new JoinInputRef(RIGHT_QUESTION, 0L, rightKeys), outputLimit));
    verify(connections, never()).lease(anyLong());
    return plan;
  }

  /** Registers one complete side: readable snapshot, saved stamp, live resolution and the compiled query. */
  private void side(long question, long dataset, long route, long binding, long connection, String object,
      long datasetVersion, PreviewRequest definition) {
    ExecutionStamp saved = new ExecutionStamp(dataset, route, binding, connection, versions(datasetVersion, 1L, 1L, 1L));
    when(questions.snapshot(eq(question), any())).thenReturn(snapshot(question, saved, definition));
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

  /** The registered logical type of the key field; the registration's own descriptor stays the null legacy channel. */
  private void register(ValueType keyType) {
    List<Field> registered = List.of(new Field("player_id", keyType, null, false),
        new Field("name", ValueType.STRING, null, false), new Field("tag", ValueType.STRING, null, false));
    datasetFields.put(LEFT_DATASET, registered);
    datasetFields.put(RIGHT_DATASET, registered);
  }

  private void describeLeft(Field... columns) throws Exception {
    when(leftSession.fields("gamedb", "player")).thenReturn(Arrays.asList(columns));
  }

  private void describeRight(Field... columns) throws Exception {
    when(rightSession.fields("gamedb", "reward")).thenReturn(Arrays.asList(columns));
  }

  private static Field text(String name) { return new Field(name, ValueType.STRING, null, false); }

  private static Field decimal(String name, String nativeType) {
    return new Field(name, ValueType.DECIMAL, nativeType, false);
  }

  private static Field integer(String name, String nativeType) {
    return new Field(name, ValueType.INTEGER, nativeType, false);
  }

  private DataSource connection(long id) {
    DataSource row = connectionRows.get(id);
    if (row == null) throw new IllegalArgumentException("连接不存在");
    return row;
  }

  private ConnectionSettings settings(DataSource source) {
    return new ConnectionSettings(ConnectorType.MYSQL, "localhost", 3306, "gamedb", "reader", null, false, false,
        null, 10);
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
    return new DatasetView(dataset, 1L, "ds" + dataset, "Dataset " + dataset, datasetFields.get(dataset),
        dataset == LEFT_DATASET ? 1L : 2L);
  }

  private static PreviewRequest definition(List<String> projection) {
    return new PreviewRequest(CTX, projection, List.of(), List.of(), 20);
  }

  private static SavedQuerySnapshot snapshot(long question, ExecutionStamp saved, PreviewRequest definition) {
    return new SavedQuerySnapshot(question, 0L, question == LEFT_QUESTION ? LEFT_DATASET : RIGHT_DATASET, 1L,
        definition, saved);
  }

  private static Map<String, Long> versions(long dataset, long route, long binding, long connection) {
    return Map.of("dataset", dataset, "route", route, "binding", binding, "connection", connection);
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
    return new Resolution("RESOLVED", routeView, bindingView, List.of(), enforced(),
        versions(datasetVersion, 1L, 1L, 1L));
  }

  private DatasetQueryPlanner.Prepared prepared(long dataset, Resolution resolution, PreviewRequest definition) {
    BindingView binding = resolution.binding();
    List<Filter> predicates = new ArrayList<>(resolution.enforcedFilters());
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

  private static String physical(BindingView binding, String logical) {
    return binding.mapping().stream().filter(mapping -> mapping.logical().equals(logical))
        .map(FieldMapping::physical).findFirst().orElse(logical);
  }

  /** The same plan with one side's compiled query replaced, for the frozen-query counter-examples (predicate-only
   * key, sort-only column and result column). */
  private static Plan withRightQuery(Plan plan, ReadRequest query) {
    SidePlan right = plan.right();
    SidePlan replaced = new SidePlan(right.side(), right.sideStatus(), right.questionId(), right.questionVersion(),
        right.datasetId(), right.gameId(), right.datasetKey(), right.context(), right.routeId(), right.bindingId(),
        right.connectionId(), right.namespace(), right.object(), right.connectionType(), right.timeoutSeconds(),
        right.dependency(), right.policyStamp(), right.projection(), right.keyFields(), right.physicalKeyColumns(),
        right.fieldMapping(), right.userFilters(), right.userSort(), right.enforcedFilters(), right.previewLimit(),
        query);
    return new Plan(plan.joinId(), plan.state(), plan.joinType(), plan.outputLimit(), plan.columns(), plan.budget(),
        plan.left(), replaced, plan.auditDigest(), plan.createdAt());
  }

  /** The same plan with another state, for the stage-boundary refusal that must not reach a repository. */
  private static Plan withState(Plan plan, String state) {
    return new Plan(plan.joinId(), state, plan.joinType(), plan.outputLimit(), plan.columns(), plan.budget(),
        plan.left(), plan.right(), plan.auditDigest(), plan.createdAt());
  }

  private static void assertContractMismatch(JoinDescribeFailure failure, Side side) {
    assertThat(failure.code()).isEqualTo("JOIN_CONTRACT_MISMATCH");
    assertThat(failure.getMessage()).isEqualTo("两侧键不能按同一契约关联");
    assertThat(failure.state()).isEqualTo(State.REJECTED);
    assertThat(failure.failedSide()).isEqualTo(side);
    assertThat(failure.failedSideText()).isEqualTo(side == null ? JoinRejection.NO_SIDE : side.name());
    assertThat(failure.rowQueries()).isZero();
    assertThat(failure.sides()).hasSize(2);
  }

  private static void assertThrownByImmutability(JoinDescribeResult result) {
    Throwable thrown = catchThrowable(() -> result.left().keys().clear());
    assertThat(thrown).isInstanceOf(UnsupportedOperationException.class);
  }

  /** The one failure of this stage, with the message checked for the fixed code text and for leaked detail. */
  private static JoinDescribeFailure failure(ThrowingCallable callable) {
    Throwable thrown = catchThrowable(callable);
    assertThat(thrown).isInstanceOf(JoinDescribeFailure.class);
    JoinDescribeFailure failure = (JoinDescribeFailure) thrown;
    assertThat(failure.getMessage()).doesNotContain("gamedb", "player_id", "reward", "SELECT", "password",
        String.valueOf(LEFT_QUESTION), String.valueOf(RIGHT_QUESTION));
    return failure;
  }

  /** This stage reads metadata and nothing else: no cursor, no verified cursor, no row query, on either side. */
  private void assertNoRowAccess() throws Exception {
    for (DataConnector.Session session : List.of(leftSession, rightSession)) {
      verify(session, never()).openCursor(any());
      verify(session, never()).openCursor(any(ReadRequest.class), any(Runnable.class));
      verify(session, never()).openVerifiedCursor(any(), any(), any(), any());
      verify(session, never()).read(any());
      verify(session, never()).uniqueKeys(any(), any());
    }
  }

  private static void authenticate(String name, String... authorities) {
    Authentication authentication = new UsernamePasswordAuthenticationToken(name, null,
        Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }
}
