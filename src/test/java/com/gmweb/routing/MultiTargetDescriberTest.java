package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.ConnectorSessions.Lease;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.PlanState;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetState;
import com.gmweb.routing.MultiTargetPlan.Plan;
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
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.mockito.InOrder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Contract of the unordered metadata preflight: one fields call per target, three field sets per design §1.2, the
 * type admission table, budget/deadline/cancellation priority and the terminal audit of the call facts. All session
 * behaviour is a stub; these tests never claim a real database or a real ResultSetMetaData.
 */
class MultiTargetDescriberTest {
  private static final long DATASET = 7L;
  /** Two known moments of different stamp width: each budget scenario is charged by its own evidence (BUDGET-TEST-01). */
  private static final Instant NANOS = Instant.parse("2026-09-30T12:34:56.123456789Z");
  private static final Instant SECONDS = Instant.parse("2026-09-30T12:34:56Z");
  private static final Context CTX_A = new Context(1L, "region-a", "channel-a", 10L);
  private static final Context CTX_B = new Context(1L, "region-a", "channel-a", 11L);

  private AuthorizationService authorization;
  private DatasetAuthorization datasetAuthorization;
  private DatasetCatalogService catalog;
  private DatasetRoutingService routing;
  private DatasetFieldAccess fieldPolicy;
  private DataConnectionService connections;
  private ConnectorCatalog connectors;
  private DatasetResultMapper results;
  private MultiTargetAudit audit;
  private MultiTargetPlanner planner;
  private MultiTargetDescriber describer;
  private ObjectMapper json;
  private DataSource connection;
  private ConnectionSettings settings;
  private DataConnector connector;
  private Lease lease;
  private DataConnector.Session session;

  @BeforeEach void setUp() {
    authorization = mock(AuthorizationService.class);
    datasetAuthorization = mock(DatasetAuthorization.class);
    catalog = mock(DatasetCatalogService.class);
    routing = mock(DatasetRoutingService.class);
    fieldPolicy = mock(DatasetFieldAccess.class);
    connections = mock(DataConnectionService.class);
    connector = mock(DataConnector.class);
    connectors = mock(ConnectorCatalog.class);
    results = mock(DatasetResultMapper.class);
    audit = mock(MultiTargetAudit.class);
    planner = new MultiTargetPlanner(authorization, datasetAuthorization, catalog, routing, fieldPolicy, connections,
        connectors, results, audit);
    json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    describer = new MultiTargetDescriber(planner, connections, audit, json);
    connection = mock(DataSource.class);
    settings = mock(ConnectionSettings.class);
    lease = mock(Lease.class);
    session = mock(DataConnector.Session.class);
    Capability capability = new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, true, true, "mysql");
    when(connection.getId()).thenReturn(50L);
    when(connection.getConfigVersion()).thenReturn(50L);
    when(connection.isEnabled()).thenReturn(true);
    when(connections.require(50L)).thenReturn(connection);
    when(connections.settings(connection)).thenReturn(settings);
    when(settings.databaseType()).thenReturn(ConnectorType.MYSQL);
    when(settings.timeoutSeconds()).thenReturn(30);
    when(connections.lease(50L)).thenReturn(lease);
    when(lease.session()).thenReturn(session);
    when(connector.capability()).thenReturn(capability);
    when(connectors.require(any())).thenReturn(connector);
    when(results.datasetPolicyStamp(any(DatasetView.class))).thenReturn("policy-stamp");
    Dataset dataset = mock(Dataset.class);
    when(catalog.require(DATASET)).thenReturn(dataset);
    when(catalog.view(dataset)).thenReturn(new DatasetView(DATASET, 1L, "players", "Players", List.of(), 7L));
    authenticate("operator", "query:read");
  }

  @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

  private static void authenticate(String name, String... authorities) {
    Authentication authentication = new UsernamePasswordAuthenticationToken(name, null,
        Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }

  private static ExpectedVersions versions() { return new ExpectedVersions(DATASET, 1L, 2L, 50L); }

  private static MultiTargetReadRequest request(Context... contexts) {
    List<TargetRef> targets = new ArrayList<>();
    long route = 100L;
    for (Context context : contexts) targets.add(new TargetRef(route++, 200L + targets.size(), context, versions()));
    return new MultiTargetReadRequest(DATASET, targets, List.of("player_id", "balance"),
        List.of(new Filter("level", Operator.GTE, "10")), List.of(new Sort("player_id", false)), 50,
        ReadMode.UNORDERED, DedupMode.NONE);
  }

  private void resolveTwoTargets(List<FieldMapping> mappingA, List<FieldMapping> mappingB,
      List<Filter> enforcedA, List<Filter> enforcedB) {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200", mappingA, enforcedA));
    when(routing.resolve(DATASET, CTX_B)).thenReturn(resolution(101L, 201L, "player_s201", mappingB, enforcedB));
  }

  private static Resolution resolution(long routeId, long bindingId, String object, List<FieldMapping> mapping,
      List<Filter> enforced) {
    RouteView route = new RouteView(routeId, DATASET, bindingId, "route-" + routeId, null, 0, true, 1L);
    BindingView binding = new BindingView(bindingId, DATASET, 50L, "source", "gamedb", object, mapping,
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 2L, null, null, null);
    return new Resolution("RESOLVED", route, binding, List.of(), enforced,
        Map.of("dataset", 7L, "route", 1L, "binding", 2L, "connection", 50L));
  }

  private static List<FieldMapping> mapping(String... pairs) {
    List<FieldMapping> mapping = new ArrayList<>();
    for (int index = 0; index < pairs.length; index += 2) mapping.add(new FieldMapping(pairs[index], pairs[index + 1]));
    return mapping;
  }

  private static Field column(String name, ValueType type, String nativeType, boolean nullable) {
    return new Field(name, type, nativeType, nullable);
  }

  private static void expectRejection(Throwable thrown, Code code, int ordinal) {
    assertThat(thrown).isInstanceOf(MultiTargetRejection.class);
    MultiTargetRejection rejection = (MultiTargetRejection) thrown;
    assertThat(rejection.code()).isEqualTo(code.code());
    assertThat(rejection.failedOrdinal()).isEqualTo(ordinal);
    assertThat(rejection.getMessage()).isEqualTo(code.message());
  }

  private void verifyNoDescribe() throws Exception {
    verify(connections, never()).lease(anyLong());
    verify(session, never()).fields(any(), any());
    verify(audit, never()).started(anyString(), anyLong(), anyInt());
    verify(session, never()).openCursor(any());
    verify(session, never()).read(any());
  }

  @Test void twoTargetsWithDifferentMappingsProduceCompatiblePreflightEvidence() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"),
        List.of(new Filter("server_id", Operator.EQ, "1")), List.of(new Filter("server_id", Operator.EQ, "2")));
    Field integer = column("x", ValueType.INTEGER, null, false);
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(
        column("player_id", ValueType.INTEGER, null, false), column("balance", ValueType.INTEGER, null, true),
        column("level", ValueType.INTEGER, null, true), column("server_id", ValueType.INTEGER, null, false)));
    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.INTEGER, null, true),
        column("lvl", ValueType.INTEGER, null, true), column("server_id", ValueType.INTEGER, null, false)));

    MultiTargetDescribeResult result = describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30),
        new AtomicBoolean());

    assertThat(result.planState()).isEqualTo(PlanState.DESCRIBED);
    assertThat(result.fieldsCalls()).isEqualTo(2);
    assertThat(result.rawBytes()).isPositive();
    assertThat(result.logicalOutput()).containsExactly("player_id", "balance", "__gm_target");
    TargetEvidence first = result.targets().get(0);
    assertThat(first.state()).isEqualTo(TargetState.DESCRIBED);
    assertThat(first.fieldsCalls()).isEqualTo(1);
    assertThat(first.compileFields()).containsExactly("player_id", "balance", "level", "server_id");
    assertThat(first.expectedResultFields()).containsExactly("player_id", "balance");
    assertThat(first.columns()).extracting(ColumnEvidence::physicalName, ColumnEvidence::resultReturned,
        ColumnEvidence::logicalName)
        .containsExactly(tuple("player_id", true, "player_id"), tuple("balance", true, "balance"),
            tuple("level", false, "level"), tuple("server_id", false, null));
    assertThat(first.columns()).allSatisfy(column -> {
      assertThat(column.describedAt()).isCloseTo(Instant.now(), within(1, ChronoUnit.MINUTES));
      assertThat(column.connectionVersion()).isEqualTo(50L);
      assertThat(column.targetOrdinal()).isZero();
    });
    assertThat(result.targets().get(1).expectedResultFields()).containsExactly("pid", "bal");
    verify(session, times(1)).fields("gamedb", "player_s200");
    verify(session, times(1)).fields("gamedb", "player_s201");
    verify(session, never()).openCursor(any());
    verify(session, never()).read(any());
    verify(connector, never()).open(any(), any(), anyLong());
    InOrder order = inOrder(audit, session);
    order.verify(audit).started(anyString(), eq(DATASET), eq(2));
    order.verify(session).fields("gamedb", "player_s200");
    order.verify(session).fields("gamedb", "player_s201");
    order.verifyNoMoreInteractions();
    verify(audit, never()).terminal(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString(), anyInt());
  }

  @Test void unplottedPredicateColumnsStayInCompileFieldsWithOneFieldsCallPerTarget() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"),
        List.of(new Filter("server_id", Operator.EQ, "1")), List.of(new Filter("server_id", Operator.EQ, "2")));
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(
        column("player_id", ValueType.INTEGER, null, false), column("balance", ValueType.INTEGER, null, true),
        column("level", ValueType.INTEGER, null, true), column("server_id", ValueType.INTEGER, null, false)));
    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.INTEGER, null, true),
        column("lvl", ValueType.INTEGER, null, true), column("server_id", ValueType.INTEGER, null, false)));

    MultiTargetDescribeResult result = describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30),
        new AtomicBoolean());

    assertThat(result.fieldsCalls()).isEqualTo(2);
    verify(session, times(2)).fields(any(), any());
    verify(session, times(1)).fields("gamedb", "player_s200");
    verify(session, times(1)).fields("gamedb", "player_s201");
    assertThat(result.targets()).allSatisfy(target -> {
      assertThat(target.compileFields()).hasSize(4);
      assertThat(target.expectedResultFields()).hasSize(2);
    });
    verify(session, never()).openCursor(any());
    verify(session, never()).read(any());
  }

  @Test void samePhysicalColumnForTwoLogicalFieldsIsLegalM41Shape() throws Exception {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("player_id", "pid", "player_name", "pid"), List.of()));
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(column("pid", ValueType.STRING, null, false)));

    MultiTargetDescribeResult result = describer.describe(new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("player_id", "player_name"), List.of(),
        List.of(), 20, ReadMode.UNORDERED, DedupMode.NONE), Duration.ofSeconds(30), new AtomicBoolean());

    assertThat(result.planState()).isEqualTo(PlanState.DESCRIBED);
    assertThat(result.targets().get(0).compileFields()).containsExactly("pid");
    assertThat(result.targets().get(0).expectedResultFields()).containsExactly("pid");
    assertThat(result.logicalOutput()).containsExactly("player_id", "player_name", "__gm_target");
  }

  @Test void sortColumnsArePartOfTheCrossTargetAdmission() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance"), mapping("player_id", "pid", "balance", "bal"),
        List.of(), List.of());
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(
        column("player_id", ValueType.INTEGER, null, false), column("balance", ValueType.INTEGER, null, false)));
    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.DECIMAL, null, false)));

    MultiTargetReadRequest sorted = new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions()), new TargetRef(101L, 201L, CTX_B, versions())),
        List.of("player_id"), List.of(), List.of(new Sort("balance", true)), 20, ReadMode.UNORDERED, DedupMode.NONE);
    assertThatThrownBy(() -> describer.describe(sorted, Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 1));
    verify(audit).terminal(eq("MULTI_TARGET_REJECTED"), anyString(), eq(DATASET), eq(2), eq(1),
        eq("MULTI_TARGET_CONTRACT_MISMATCH"), eq(2));

    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.INTEGER, null, false)));
    assertThat(describer.describe(sorted, Duration.ofSeconds(30), new AtomicBoolean()).planState())
        .isEqualTo(PlanState.DESCRIBED);
  }

  @Test void bigintUnsignedAndSameDecimalPrecisionPassTheAdmissionTable() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(
        column("player_id", ValueType.INTEGER, "BIGINT UNSIGNED", false),
        column("balance", ValueType.DECIMAL, "DECIMAL(10,2)", true),
        column("level", ValueType.INTEGER, null, true)));
    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, "BIGINT UNSIGNED", false),
        column("bal", ValueType.DECIMAL, "DECIMAL(10,2)", true),
        column("lvl", ValueType.INTEGER, null, true)));

    MultiTargetDescribeResult result = describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30),
        new AtomicBoolean());

    assertThat(result.planState()).isEqualTo(PlanState.DESCRIBED);
    assertThat(result.targets()).extracting(TargetEvidence::state).containsExactly(TargetState.DESCRIBED,
        TargetState.DESCRIBED);
  }

  @Test void differentScaleMissingColumnOrIncompatibleNativeTypeRejectsTheLaterOrdinal() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(
        column("player_id", ValueType.INTEGER, null, false), column("balance", ValueType.DECIMAL, "DECIMAL(10,1)", true),
        column("level", ValueType.INTEGER, null, true)));

    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.DECIMAL, "DECIMAL(10,2)", true),
        column("lvl", ValueType.INTEGER, null, true)));
    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 1));

    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, "BIGINT UNSIGNED", false), column("bal", ValueType.DECIMAL, "DECIMAL(10,1)", true),
        column("lvl", ValueType.INTEGER, null, true)));
    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 1));

    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.DECIMAL, null, true),
        column("lvl", ValueType.INTEGER, null, true)));
    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 1));

    when(session.fields("gamedb", "player_s201")).thenReturn(List.of(
        column("pid", ValueType.INTEGER, null, false), column("lvl", ValueType.INTEGER, null, true)));
    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 1));

    verify(audit, times(4)).terminal(eq("MULTI_TARGET_REJECTED"), anyString(), eq(DATASET), eq(2), eq(1),
        eq("MULTI_TARGET_CONTRACT_MISMATCH"), eq(2));
    verify(session, never()).openCursor(any());
    verify(session, never()).read(any());
  }

  @Test void secondTargetFieldsFailureKeepsFirstTargetResourcesClosedAndFactsAccurate() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(column("player_id", ValueType.INTEGER, null, false),
        column("balance", ValueType.INTEGER, null, true), column("level", ValueType.INTEGER, null, true)));
    when(session.fields("gamedb", "player_s201")).thenThrow(new RuntimeException("metadata unavailable"));

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 1));

    verify(lease, times(2)).close();
    verify(session, times(1)).fields("gamedb", "player_s200");
    verify(session, times(1)).fields("gamedb", "player_s201");
    verify(session, never()).openCursor(any());
    verify(session, never()).read(any());
    verify(audit).started(anyString(), eq(DATASET), eq(2));
    verify(audit).terminal(eq("MULTI_TARGET_REJECTED"), anyString(), eq(DATASET), eq(2), eq(1),
        eq("MULTI_TARGET_CONTRACT_MISMATCH"), eq(2));
  }

  @Test void deadlineBeforeAndAfterTheCallAndCancelledOverlapAreDecidedByPriority() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields(any(), any())).thenAnswer(invocation -> {
      Thread.sleep(300);
      return List.of(column("player_id", ValueType.INTEGER, null, false),
          column("balance", ValueType.INTEGER, null, true), column("level", ValueType.INTEGER, null, true));
    });

    assertThatThrownBy(() -> describer.describe(request(CTX_A), Duration.ofNanos(1), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.TIMEOUT, MultiTargetRejection.NO_TARGET_ORDINAL));
    verify(session, never()).fields(any(), any());
    verify(audit).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(1), eq(-1),
        eq("MULTI_TARGET_TIMEOUT"), eq(0));

    assertThatThrownBy(() -> describer.describe(request(CTX_A), Duration.ofMillis(150), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.TIMEOUT, 0));
    verify(session, times(1)).fields(any(), any());
    verify(audit).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(1), eq(0),
        eq("MULTI_TARGET_TIMEOUT"), eq(1));

    AtomicBoolean cancelled = new AtomicBoolean(true);
    assertThatThrownBy(() -> describer.describe(request(CTX_A), Duration.ofNanos(1), cancelled))
        .satisfies(thrown -> expectRejection(thrown, Code.CANCELLED, MultiTargetRejection.NO_TARGET_ORDINAL));
    verify(audit).terminal(eq("MULTI_TARGET_CANCELLED"), anyString(), eq(DATASET), eq(1), eq(-1),
        eq("MULTI_TARGET_CANCELLED"), eq(0));
    verify(session, times(1)).fields(any(), any());
  }

  @Test void describeByteBudgetAdmitsTheExactLimitAndFailsOneByteMore() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields(any(), any())).thenAnswer(invocation -> "player_s200".equals(invocation.getArgument(1))
        ? List.of(column("player_id", ValueType.INTEGER, null, false),
            column("balance", ValueType.INTEGER, null, true), column("level", ValueType.INTEGER, null, true))
        : List.of(column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.INTEGER, null, true),
            column("lvl", ValueType.INTEGER, null, true)));

    // H05-DESCRIBE-BUDGET-TEST-01: used may not be lent between stamps of different width, so each known moment
    // proves the exact admission and the one-byte overflow on its own serialized evidence (six stamped columns).
    int nanos = boundaryOnOwnStamp(NANOS);
    int seconds = boundaryOnOwnStamp(SECONDS);
    assertThat(nanos - seconds).isEqualTo(6 * (width(NANOS) - width(SECONDS)));

    verify(audit, times(2)).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(2), eq(1),
        eq("MULTI_TARGET_BUDGET"), eq(2));
    verify(lease, times(12)).close();
  }

  /**
   * Pins one known moment and runs the two-target cumulative boundary on that moment's own evidence: the control
   * admits, the exact ceiling admits again with the same rawBytes and both fields calls kept, one byte less fails
   * the second ordinal after both fields calls with the lease closed. Nothing is lent across moments.
   */
  private int boundaryOnOwnStamp(Instant moment) throws Exception {
    describer.describeAt(() -> moment);
    MultiTargetDescribeResult control = describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30),
        MultiTargetDescribeBudget.PREVIEW_RAW_BYTES, new AtomicBoolean());
    assertThat(control.planState()).isEqualTo(PlanState.DESCRIBED);
    int used = control.rawBytes();
    assertThat(used).isPositive();

    MultiTargetDescribeResult exact = describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), used,
        new AtomicBoolean());
    assertThat(exact.planState()).isEqualTo(PlanState.DESCRIBED);
    assertThat(exact.fieldsCalls()).isEqualTo(2);
    assertThat(exact.rawBytes()).isEqualTo(used);

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), used - 1,
        new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.BUDGET, 1));
    return used;
  }

  /** Width of one stamped occurrence inside the evidence JSON, measured through the production mapper. */
  private int width(Instant moment) throws Exception {
    return json.writeValueAsString(moment).length() - 2;
  }

  @Test void orderedAndExplicitKeyRequestsAreStableRejectedWithZeroDescribe() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id"), mapping("player_id", "pid"), List.of(), List.of());
    // H05-MULTI-TARGET-READ-ORDERED R1: an ORDERED request without a registered stable key, an EXPLICIT_KEY request
    // and a plan-only request are all E1 request-shape violations and stay refused before any external call. The
    // standalone describe entry additionally keeps rejecting a well-formed ORDERED request (below).
    MultiTargetReadRequest ordered = new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions()), new TargetRef(101L, 201L, CTX_B, versions())),
        List.of("player_id"), List.of(), List.of(), 20, ReadMode.ORDERED, DedupMode.NONE);
    assertThatThrownBy(() -> describer.describe(ordered, Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, MultiTargetRejection.NO_TARGET_ORDINAL));
    MultiTargetReadRequest dedup = new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("player_id"), List.of(), List.of(), 20,
        ReadMode.UNORDERED, DedupMode.EXPLICIT_KEY);
    assertThatThrownBy(() -> describer.describe(dedup, Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, MultiTargetRejection.NO_TARGET_ORDINAL));
    MultiTargetReadRequest planOnly = new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("player_id"), List.of(), List.of(), 20);
    assertThatThrownBy(() -> describer.describe(planOnly, Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, MultiTargetRejection.NO_TARGET_ORDINAL));
    MultiTargetReadRequest registered = new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions()), new TargetRef(101L, 201L, CTX_B, versions())),
        List.of("player_id"), List.of(), List.of(), 20, ReadMode.ORDERED, DedupMode.NONE, List.of("player_id"));
    assertThatThrownBy(() -> describer.describe(registered, Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, MultiTargetRejection.NO_TARGET_ORDINAL));
    verifyNoDescribe();
    // The two E1 request-shape refusals (ORDERED without a key, EXPLICIT_KEY) are plan-stage rejections and the
    // planner writes their one REJECTED record each; the plan-only request passes planning and is refused by this
    // standalone UNORDERED-only entry, exactly like the well-formed ORDERED request.
    verify(audit, times(2)).rejected(any(MultiTargetRejection.class), eq(DATASET));
    verify(audit, times(2)).terminal(eq("MULTI_TARGET_REJECTED"), anyString(), eq(DATASET), anyInt(),
        eq(MultiTargetRejection.NO_TARGET_ORDINAL), eq("MULTI_TARGET_CONTRACT_MISMATCH"), eq(0));
  }

  @Test void missingOrDuplicateMappingRejectsWithoutStartedAuditOrFieldsCall() throws Exception {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("player_id", "pid"), List.of()));
    when(session.fields(any(), any())).thenReturn(List.of(column("pid", ValueType.INTEGER, null, false)));

    assertThatThrownBy(() -> describer.describe(new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("player_id", "balance"), List.of(), List.of(),
        20, ReadMode.UNORDERED, DedupMode.NONE), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));

    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("player_id", "pid", "player_id", "pid2"), List.of()));
    assertThatThrownBy(() -> describer.describe(new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("player_id"), List.of(), List.of(), 20,
        ReadMode.UNORDERED, DedupMode.NONE), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));

    verifyNoDescribe();
    verify(audit, times(2)).terminal(eq("MULTI_TARGET_REJECTED"), anyString(), eq(DATASET), eq(1), eq(0),
        eq("MULTI_TARGET_CONTRACT_MISMATCH"), eq(0));
  }

  @Test void planStageRejectionsStayAtZeroDescribeWithNoStartedAudit() throws Exception {
    doThrow(new AccessDeniedException("当前账号没有此数据集和所选范围的读取授权"))
        .when(datasetAuthorization).require(DATASET, CTX_B);
    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.FORBIDDEN, 1));
    verifyNoDescribe();
    verify(audit, never()).terminal(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString(), anyInt());

    doNothing().when(datasetAuthorization).require(DATASET, CTX_B);
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_shared",
        mapping("player_id", "pid"), List.of()));
    when(routing.resolve(DATASET, CTX_B)).thenReturn(resolution(101L, 201L, "player_shared",
        mapping("player_id", "pid"), List.of()));
    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.DUPLICATE_SOURCE, 1));
    verifyNoDescribe();
  }

  @Test void directPlanStillTouchesNoSessionLeaseOrCursor() throws Exception {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("player_id", "pid"), List.of()));
    when(session.fields(any(), any())).thenReturn(List.of(column("pid", ValueType.INTEGER, null, false)));

    Plan plan = planner.plan(new MultiTargetReadRequest(DATASET, List.of(new TargetRef(100L, 200L, CTX_A, versions())),
        List.of("player_id"), List.of(), List.of(), 20));

    assertThat(plan.state()).isEqualTo(MultiTargetPlan.STATE_PLANNED);
    verify(connections, never()).lease(anyLong());
    verifyNoInteractions(session);
    verify(connector, never()).open(any(), any(), anyLong());
  }

  @Test void terminalAuditSummaryCarriesTheFivePlanLevelCounters() {
    AuditService auditService = mock(AuditService.class);
    MultiTargetAudit writer = new MultiTargetAudit(auditService);

    writer.terminal("MULTI_TARGET_FAILED", "mtp-9", DATASET, 2, 1, "MULTI_TARGET_TIMEOUT", 1);

    org.mockito.ArgumentCaptor<String> detail = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(auditService).record(anyString(), eq("MULTI_TARGET_FAILED"), eq("7"), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-9,targetCount=2,failedOrdinal=1,code=MULTI_TARGET_TIMEOUT,"
        + "scannedRows=0,fields=1,uniqueness=0,leaseAttempts=0,dispatches=0,rowQueries=0");
    assertThat(detail.getValue()).doesNotContain("player_s", "gamedb", "pid", "SELECT", "password");
  }

  // ---- H05-DESCRIBE-GUARD-01: one priority ladder over every boundary, explicit current ordinal ----

  @Test void cancellationDuringFieldsThenThrowIsCancelledNotContractMismatch() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    AtomicBoolean cancelled = new AtomicBoolean();
    when(session.fields("gamedb", "player_s200")).thenAnswer(invocation -> {
      cancelled.set(true);
      throw new RuntimeException("controlled fields failure after cancellation");
    });

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), cancelled))
        .satisfies(thrown -> expectRejection(thrown, Code.CANCELLED, 0));

    verify(connections, times(1)).lease(anyLong());
    verify(lease, times(1)).close();
    verify(session, times(1)).fields(any(), any());
    verify(session, never()).openCursor(any());
    verify(audit).terminal(eq("MULTI_TARGET_CANCELLED"), anyString(), eq(DATASET), eq(2), eq(0),
        eq("MULTI_TARGET_CANCELLED"), eq(1));
  }

  @Test void cancellationWithLegalColumnsAndALowByteCeilingIsCancelledNotBudget() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    AtomicBoolean cancelled = new AtomicBoolean();
    when(session.fields("gamedb", "player_s200")).thenAnswer(invocation -> {
      cancelled.set(true);
      return List.of(column("player_id", ValueType.INTEGER, null, false),
          column("balance", ValueType.INTEGER, null, true), column("level", ValueType.INTEGER, null, true));
    });

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), 1, cancelled))
        .satisfies(thrown -> expectRejection(thrown, Code.CANCELLED, 0));

    verify(session, times(1)).fields(any(), any());
    verify(audit).terminal(eq("MULTI_TARGET_CANCELLED"), anyString(), eq(DATASET), eq(2), eq(0),
        eq("MULTI_TARGET_CANCELLED"), eq(1));
  }

  @Test void cancellationInsideLeaseAcquisitionRunsZeroFieldsAndReleasesTheLease() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    AtomicBoolean cancelled = new AtomicBoolean();
    when(connections.lease(50L)).thenAnswer(invocation -> {
      cancelled.set(true);
      return lease;
    });

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), cancelled))
        .satisfies(thrown -> expectRejection(thrown, Code.CANCELLED, 0));

    verify(connections, times(1)).lease(anyLong());
    verify(session, never()).fields(any(), any());
    verify(lease, times(1)).close();
    verify(audit).terminal(eq("MULTI_TARGET_CANCELLED"), anyString(), eq(DATASET), eq(2), eq(0),
        eq("MULTI_TARGET_CANCELLED"), eq(0));
  }

  @Test void cancellationAtTheFirstLeaseCloseKeepsTheCurrentOrdinal() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    AtomicBoolean cancelled = new AtomicBoolean();
    when(session.fields(any(), any())).thenAnswer(invocation -> "player_s200".equals(invocation.getArgument(1))
        ? List.of(column("player_id", ValueType.INTEGER, null, false),
            column("balance", ValueType.INTEGER, null, true), column("level", ValueType.INTEGER, null, true))
        : List.of(column("pid", ValueType.INTEGER, null, false), column("bal", ValueType.INTEGER, null, true),
            column("lvl", ValueType.INTEGER, null, true)));
    doAnswer(invocation -> { cancelled.set(true); return null; }).when(lease).close();

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), cancelled))
        .satisfies(thrown -> expectRejection(thrown, Code.CANCELLED, 0));

    verify(session, times(1)).fields(any(), any());
    verify(lease, times(1)).close();
    verify(audit).terminal(eq("MULTI_TARGET_CANCELLED"), anyString(), eq(DATASET), eq(2), eq(0),
        eq("MULTI_TARGET_CANCELLED"), eq(1));
  }

  @Test void deadlineOverlappingAPlainFailureResolvesToTimeout() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields(any(), any())).thenAnswer(invocation -> {
      Thread.sleep(250);
      throw new RuntimeException("controlled plain failure after the deadline");
    });

    assertThatThrownBy(() -> describer.describe(request(CTX_A), Duration.ofMillis(100), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.TIMEOUT, 0));
    verify(audit).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(1), eq(0),
        eq("MULTI_TARGET_TIMEOUT"), eq(1));
  }

  @Test void deadlineOverlappingTheByteBudgetResolvesToTimeout() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(session.fields(any(), any())).thenAnswer(invocation -> {
      Thread.sleep(250);
      return List.of(column("player_id", ValueType.INTEGER, null, false),
          column("balance", ValueType.INTEGER, null, true), column("level", ValueType.INTEGER, null, true));
    });

    assertThatThrownBy(() -> describer.describe(request(CTX_A), Duration.ofMillis(100), 1, new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.TIMEOUT, 0));
    verify(audit).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(1), eq(0),
        eq("MULTI_TARGET_TIMEOUT"), eq(1));
  }

  // ---- H05-DESCRIBE-VERSION-01: describe evidence only from the version it actually read ----

  @Test void connectionVersionDriftBeforeTheLeaseRejectsWithZeroFields() throws Exception {
    resolveTwoTargets(mapping("player_id", "player_id", "balance", "balance", "level", "level"),
        mapping("player_id", "pid", "balance", "bal", "level", "lvl"), List.of(), List.of());
    when(connection.getConfigVersion()).thenReturn(51L);

    assertThatThrownBy(() -> describer.describe(request(CTX_A, CTX_B), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.REBINDED, 0));

    verify(connections, never()).lease(anyLong());
    verify(session, never()).fields(any(), any());
    verify(audit).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(2), eq(0),
        eq("MULTI_TARGET_REBINDED"), eq(0));
  }

  @Test void connectionVersionDriftDuringFieldsKeepsTheCallFactButNeverReturnsDescribed() throws Exception {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("player_id", "player_id", "balance", "balance", "level", "level"), List.of()));
    when(session.fields("gamedb", "player_s200")).thenReturn(List.of(
        column("player_id", ValueType.INTEGER, null, false), column("balance", ValueType.INTEGER, null, true),
        column("level", ValueType.INTEGER, null, true)));
    when(connection.getConfigVersion()).thenReturn(50L, 51L);

    assertThatThrownBy(() -> describer.describe(request(CTX_A), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.REBINDED, 0));

    verify(session, times(1)).fields("gamedb", "player_s200");
    verify(session, never()).openCursor(any());
    verify(audit).terminal(eq("MULTI_TARGET_FAILED"), anyString(), eq(DATASET), eq(1), eq(0),
        eq("MULTI_TARGET_REBINDED"), eq(1));
  }

  // ---- H05-DESCRIBE-TYPE-01: per-target evidence gate before any cross-target comparison ----

  @Test void singleTargetDecimalWithoutDescriptorIsRejectedByItsOwnEvidence() throws Exception {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("balance", "balance"), List.of()));
    when(session.fields("gamedb", "player_s200"))
        .thenReturn(List.of(column("balance", ValueType.DECIMAL, null, true)));

    assertThatThrownBy(() -> describer.describe(new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("balance"), List.of(), List.of(), 20,
        ReadMode.UNORDERED, DedupMode.NONE), Duration.ofSeconds(30), new AtomicBoolean()))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));

    verify(session, times(1)).fields(any(), any());
    verify(audit).terminal(eq("MULTI_TARGET_REJECTED"), anyString(), eq(DATASET), eq(1), eq(0),
        eq("MULTI_TARGET_CONTRACT_MISMATCH"), eq(1));
  }

  @Test void singleTargetStrictDecimalAndLegacyNullNativeCategoriesAdmitTheirOwnEvidence() throws Exception {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("balance", "balance"), List.of()));
    when(session.fields("gamedb", "player_s200"))
        .thenReturn(List.of(column("balance", ValueType.DECIMAL, "DECIMAL(10,2)", true)));
    MultiTargetReadRequest single = new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions())), List.of("balance"), List.of(), List.of(), 20,
        ReadMode.UNORDERED, DedupMode.NONE);

    MultiTargetDescribeResult decimal = describer.describe(single, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(decimal.planState()).isEqualTo(PlanState.DESCRIBED);
    assertThat(decimal.fieldsCalls()).isEqualTo(1);
    assertThat(decimal.targets().get(0).columns())
        .extracting(ColumnEvidence::valueType, ColumnEvidence::nativeType)
        .containsExactly(tuple(ValueType.DECIMAL, "DECIMAL(10,2)"));

    when(session.fields("gamedb", "player_s200"))
        .thenReturn(List.of(column("balance", ValueType.INTEGER, null, true)));
    MultiTargetDescribeResult legacy = describer.describe(single, Duration.ofSeconds(30), new AtomicBoolean());
    assertThat(legacy.planState()).isEqualTo(PlanState.DESCRIBED);
    assertThat(legacy.targets().get(0).columns())
        .extracting(ColumnEvidence::valueType, ColumnEvidence::nativeType)
        .containsExactly(tuple(ValueType.INTEGER, null));
  }
}
