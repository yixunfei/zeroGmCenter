package com.gmweb.routing;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataConnector;
import com.gmweb.datasource.DataContract.Capability;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetContract.TargetSelection;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.MultiTargetRejection.Code;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.security.AuthorizationService;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Contract of the explicit multi-target plan build: shape, authorization, resolution, versions, duplicates, audit. */
class MultiTargetPlannerTest {
  private static final long DATASET = 7L;
  private static final Context CTX = new Context(1L, "region-a", "channel-a", 10L);

  private AuthorizationService authorization;
  private DatasetAuthorization datasetAuthorization;
  private DatasetCatalogService catalog;
  private DatasetRoutingService routing;
  private DatasetFieldAccess fields;
  private DataConnectionService connections;
  private ConnectorCatalog connectors;
  private DatasetResultMapper results;
  private MultiTargetAudit audit;
  private MultiTargetPlanner planner;
  private DataConnector connector;
  private DataSource connection;
  private Capability capability;

  @BeforeEach void setUp() {
    authorization = mock(AuthorizationService.class);
    datasetAuthorization = mock(DatasetAuthorization.class);
    catalog = mock(DatasetCatalogService.class);
    routing = mock(DatasetRoutingService.class);
    fields = mock(DatasetFieldAccess.class);
    connections = mock(DataConnectionService.class);
    connector = mock(DataConnector.class);
    connectors = mock(ConnectorCatalog.class);
    results = mock(DatasetResultMapper.class);
    audit = mock(MultiTargetAudit.class);
    planner = new MultiTargetPlanner(authorization, datasetAuthorization, catalog, routing, fields, connections,
        connectors, results, audit);
    connection = mock(DataSource.class);
    ConnectionSettings settings = mock(ConnectionSettings.class);
    capability = new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, true, true, "mysql");
    when(connection.getId()).thenReturn(50L);
    when(connection.isEnabled()).thenReturn(true);
    when(connections.require(anyLong())).thenReturn(connection);
    when(connections.settings(any())).thenReturn(settings);
    when(settings.databaseType()).thenReturn(ConnectorType.MYSQL);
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

  private static ExpectedVersions versions() {
    return new ExpectedVersions(DATASET, 1L, 2L, 50L);
  }

  private static TargetRef target(long route, long binding, Context context) {
    return new TargetRef(route, binding, context, versions());
  }

  private static MultiTargetReadRequest request(TargetRef... targets) {
    return new MultiTargetReadRequest(DATASET, List.of(targets), List.of("player_id", "balance"),
        List.of(new Filter("level", Operator.GTE, "10")), List.of(new Sort("player_id", false)), 50);
  }

  private Resolution resolution(long routeId, long bindingId, String object, List<Filter> enforced) {
    RouteView route = new RouteView(routeId, DATASET, bindingId, "route-" + routeId, null, 0, true, 1L);
    BindingView binding = new BindingView(bindingId, DATASET, 50L, "source", "gamedb", object,
        List.of(new FieldMapping("player_id", "player_id")), List.of(), List.of(), Distribution.DEDICATED_OBJECT,
        true, 2L, null);
    return new Resolution("RESOLVED", route, binding, List.of(), enforced,
        Map.of("dataset", 7L, "route", 1L, "binding", 2L, "connection", 50L));
  }

  private static List<Filter> enforced() { return List.of(new Filter("lang", Operator.EQ, "zh")); }

  private static void expectRejection(Throwable thrown, Code code, int ordinal) {
    assertThat(thrown).isInstanceOf(MultiTargetRejection.class);
    MultiTargetRejection rejection = (MultiTargetRejection) thrown;
    assertThat(rejection.code()).isEqualTo(code.code());
    assertThat(rejection.failedOrdinal()).isEqualTo(ordinal);
    assertThat(rejection.getMessage()).isEqualTo(code.message());
  }

  @Test void buildsSingleExplicitTargetFromBindingAndResolution() {
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200", enforced()));

    Plan plan = planner.plan(request(target(100L, 200L, CTX)));

    assertThat(plan.state()).isEqualTo(MultiTargetPlan.STATE_PLANNED);
    assertThat(plan.completenessRule()).isEqualTo(MultiTargetPlan.COMPLETENESS_ALL_REQUIRED_FAIL_CLOSED);
    assertThat(plan.targetCount()).isEqualTo(1);
    TargetPlan target = plan.targets().get(0);
    assertThat(target.ordinal()).isZero();
    assertThat(target.namespace()).isEqualTo("gamedb");
    assertThat(target.object()).isEqualTo("player_s200");
    assertThat(target.enforcedFilters()).isEqualTo(enforced());
    assertThat(target.versions()).isEqualTo(MultiTargetPlan.FrozenVersions.of(versions()));
    assertThat(target.policyStamp()).isEqualTo("policy-stamp");
    assertThat(plan.query().fields()).containsExactly("player_id", "balance");
    assertThat(plan.query().limit()).isEqualTo(50);
    assertThat(plan.auditDigest()).hasSize(64).isEqualTo(MultiTargetPlan.digestOf(MultiTargetPlan.canonicalDigestText(plan)));
    assertThat(target.dependency().connectionId()).isEqualTo(50L);
    verify(fields).require(DATASET, List.of("player_id", "balance"), List.of(new Filter("level", Operator.GTE, "10")),
        List.of(new Sort("player_id", false)));
    verify(results).datasetPolicyStamp(any(DatasetView.class));
    verify(audit, never()).rejected(any(), anyLong());
  }

  @Test void plansAnExplicitTargetAtItsInitialVersions() {
    Resolution fixture = resolution(100L, 200L, "players", enforced());
    when(routing.resolve(DATASET, CTX)).thenReturn(new Resolution(fixture.status(), fixture.route(),
        fixture.binding(), fixture.candidates(), fixture.enforcedFilters(),
        Map.of("dataset", 0L, "route", 0L, "binding", 0L, "connection", 0L)));
    ExpectedVersions initial = new ExpectedVersions(0L, 0L, 0L, 0L);

    var plan = planner.plan(request(new TargetRef(100L, 200L, CTX, initial)));

    assertThat(plan.targets().get(0).versions()).isEqualTo(MultiTargetPlan.FrozenVersions.of(initial));
  }

  @Test void buildsEightDistinctTargetsKeepingInputOrder() {
    List<TargetRef> targets = new ArrayList<>();
    for (int ordinal = 0; ordinal < 8; ordinal++) {
      Context context = new Context(1L, "region-a", "channel-a", (long) ordinal);
      targets.add(target(100L + ordinal, 200L + ordinal, context));
      when(routing.resolve(DATASET, context))
          .thenReturn(resolution(100L + ordinal, 200L + ordinal, "player_" + ordinal, enforced()));
    }

    Plan plan = planner.plan(new MultiTargetReadRequest(DATASET, List.copyOf(targets), List.of("player_id"),
        List.of(), List.of(), 20));

    assertThat(plan.targets()).extracting(TargetPlan::ordinal).containsExactly(0, 1, 2, 3, 4, 5, 6, 7);
    assertThat(plan.targets()).extracting(TargetPlan::routeId).containsExactly(100L, 101L, 102L, 103L, 104L, 105L, 106L, 107L);
    assertThat(plan.targets()).extracting(TargetPlan::object)
        .containsExactly("player_0", "player_1", "player_2", "player_3", "player_4", "player_5", "player_6", "player_7");
  }

  @Test void adminShortCircuitIsDelegatedAndConfigWriteAloneIsNeverInspected() {
    authenticate("admin", "query:read", "config:write");
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200", enforced()));

    Plan plan = planner.plan(request(target(100L, 200L, CTX)));

    assertThat(plan.targetCount()).isEqualTo(1);
    verify(authorization).require(any(Authentication.class), eq("query:read"));
    verify(datasetAuthorization).require(DATASET, CTX);
  }

  @Test void oneUnauthorizedTargetRejectsWholePlanBeforeAnyResolution() {
    authenticate("operator", "query:read", "config:write");
    doThrow(new AccessDeniedException("当前账号没有此数据集和所选范围的读取授权"))
        .when(datasetAuthorization).require(DATASET, CTX);

    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.FORBIDDEN, 0));
    verifyNoInteractions(routing);
    verify(audit).rejected(any(MultiTargetRejection.class), eq(DATASET));
  }

  @Test void entryRequiresQueryRead() {
    doThrow(new AccessDeniedException("缺少权限")).when(authorization).require(any(Authentication.class), eq("query:read"));

    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.FORBIDDEN, MultiTargetRejection.NO_TARGET_ORDINAL));
    verifyNoInteractions(routing, catalog);
  }

  @Test void zeroAndNineTargetsAreRejectedBeforeAnyLookup() {
    assertThatThrownBy(() -> planner.plan(new MultiTargetReadRequest(DATASET, List.of(), List.of("player_id"),
        List.of(), List.of(), 20)))
        .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, MultiTargetRejection.NO_TARGET_ORDINAL));
    List<TargetRef> nine = new ArrayList<>();
    for (int ordinal = 0; ordinal < 9; ordinal++) nine.add(target(100L + ordinal, 200L + ordinal, CTX));
    assertThatThrownBy(() -> planner.plan(new MultiTargetReadRequest(DATASET, nine, List.of("player_id"),
        List.of(), List.of(), 20)))
        .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, MultiTargetRejection.NO_TARGET_ORDINAL));
    verifyNoInteractions(routing, catalog, datasetAuthorization);
    verify(audit, times(2)).rejected(any(MultiTargetRejection.class), eq(DATASET));
  }

  @Test void missingDimensionsAndWildcardSelectionsAreRejected() {
    List<TargetRef> incomplete = List.of(
        new TargetRef(null, 200L, CTX, versions()),
        new TargetRef(100L, null, CTX, versions()),
        new TargetRef(100L, 200L, null, versions()),
        new TargetRef(100L, 200L, CTX, null),
        new TargetRef(100L, 200L, CTX, new ExpectedVersions(DATASET, 100L, 200L, null)),
        new TargetRef(100L, 200L, CTX, new ExpectedVersions(DATASET, 1L, -1L, 50L)),
        new TargetRef(TargetSelection.ANY, 100L, 200L, CTX, versions()),
        new TargetRef(TargetSelection.REMAINING, 100L, 200L, CTX, versions()),
        new TargetRef(null, null, new Context(null, null, null, 10L), null));
    for (TargetRef incompleteTarget : incomplete)
      assertThatThrownBy(() -> planner.plan(request(incompleteTarget)))
          .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, 0));
    verifyNoInteractions(routing, catalog);
  }

  @Test void duplicateRequestTargetIsRejectedAtTheLaterOrdinal() {
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX), target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, 1));
    verifyNoInteractions(routing, catalog);
  }

  /**
   * H05-MULTI-TARGET-READ-ORDERED R1: the mode/dedup/stable-key combination is E1 request shape. An ORDERED request
   * is planned only with 1..3 explicitly registered, mutually distinct logical fields; a missing key, a repeated key
   * field, an oversized key and every EXPLICIT_KEY request are refused before any lookup, never silently planned as
   * unordered.
   */
  @Test void orderedShapeRequiresARegisteredStableKeyAndRefusesExplicitKey() {
    List<TargetRef> targets = List.of(target(100L, 200L, CTX));
    for (MultiTargetReadRequest invalid : List.of(
        new MultiTargetReadRequest(DATASET, targets, List.of("player_id"), List.of(), List.of(), 20,
            MultiTargetContract.ReadMode.ORDERED, MultiTargetContract.DedupMode.NONE),
        new MultiTargetReadRequest(DATASET, targets, List.of("player_id"), List.of(), List.of(), 20,
            MultiTargetContract.ReadMode.ORDERED, MultiTargetContract.DedupMode.NONE, List.of()),
        new MultiTargetReadRequest(DATASET, targets, List.of("player_id"), List.of(), List.of(), 20,
            MultiTargetContract.ReadMode.ORDERED, MultiTargetContract.DedupMode.NONE, List.of("player_id", "player_id")),
        new MultiTargetReadRequest(DATASET, targets, List.of("player_id"), List.of(), List.of(), 20,
            MultiTargetContract.ReadMode.ORDERED, MultiTargetContract.DedupMode.NONE,
            List.of("a", "b", "c", "d")),
        new MultiTargetReadRequest(DATASET, targets, List.of("player_id"), List.of(), List.of(), 20,
            MultiTargetContract.ReadMode.UNORDERED, MultiTargetContract.DedupMode.EXPLICIT_KEY, List.of("player_id"))))
      assertThatThrownBy(() -> planner.plan(invalid))
          .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, MultiTargetRejection.NO_TARGET_ORDINAL));

    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200", enforced()));
    Plan ordered = planner.plan(new MultiTargetReadRequest(DATASET, targets, List.of("player_id"), List.of(),
        List.of(), 20, MultiTargetContract.ReadMode.ORDERED, MultiTargetContract.DedupMode.NONE,
        List.of("player_id")));
    assertThat(ordered.mode()).isEqualTo(MultiTargetContract.ReadMode.ORDERED);
    assertThat(ordered.dedup()).isEqualTo(MultiTargetContract.DedupMode.NONE);
    assertThat(ordered.query().stableKey()).containsExactly("player_id");
  }

  @Test void unresolvedAmbiguousAndDriftedTargetsRejectTheWholePlan() throws Exception {
    when(routing.resolve(DATASET, CTX)).thenReturn(new Resolution("NO_MATCH", null, null, List.of(), List.of(),
        Map.of("dataset", 7L)));
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.NOT_FOUND, 0));

    when(routing.resolve(DATASET, CTX)).thenThrow(new IllegalStateException("路由存在歧义，已阻止读取"));
    when(catalog.requireBinding(200L)).thenReturn(mock(DatasetBinding.class));
    when(catalog.view(any(DatasetBinding.class))).thenReturn(new BindingView(200L, DATASET, 50L,
        "source", "gamedb", "player_s200", List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 2L, null));
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.AMBIGUOUS, 0));

    doReturn(resolution(101L, 200L, "player_s200", enforced())).when(routing).resolve(DATASET, CTX);
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.AMBIGUOUS, 0));

    doReturn(resolution(100L, 201L, "player_s201", enforced())).when(routing).resolve(DATASET, CTX);
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.AMBIGUOUS, 0));

    doReturn(new Resolution("RESOLVED", resolution(100L, 200L, "player_s200", enforced()).route(),
        resolution(100L, 200L, "player_s200", enforced()).binding(), List.of(), enforced(),
        Map.of("dataset", 7L, "route", 9L, "binding", 2L, "connection", 50L)))
        .when(routing).resolve(DATASET, CTX);
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.REBINDED, 0));

    verify(connector, never()).open(any(), any(), anyLong());
    verify(audit, times(5)).rejected(any(MultiTargetRejection.class), eq(DATASET));
  }

  @Test void disabledBindingOrConnectionIsNotFound() {
    doThrow(new IllegalStateException("绑定已禁用")).when(routing).resolve(DATASET, CTX);
    DatasetBinding disabled = mock(DatasetBinding.class);
    when(catalog.requireBinding(200L)).thenReturn(disabled);
    when(catalog.view(disabled)).thenReturn(new BindingView(200L, DATASET, 50L, "source", "gamedb", "player_s200",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, false, 2L, null));
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.NOT_FOUND, 0));

    when(catalog.view(disabled)).thenReturn(new BindingView(200L, DATASET, 50L, "source", "gamedb", "player_s200",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 2L, null));
    when(connection.isEnabled()).thenReturn(false);
    doThrow(new IllegalStateException("路由目标连接已禁用")).when(routing).resolve(DATASET, CTX);
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.NOT_FOUND, 0));
  }

  @Test void connectorCapabilityMustCoverFiltersAndSort() throws Exception {
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200", enforced()));
    when(connector.capability()).thenReturn(new Capability(ConnectorType.MYSQL, "MySQL", true, true, false, true, true, "no filter"));
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));

    when(connector.capability()).thenReturn(new Capability(ConnectorType.MYSQL, "MySQL", true, true, true, false, true, "no sort"));
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));

    when(connector.capability()).thenReturn(new Capability(ConnectorType.MYSQL, "MySQL", false, true, true, true, true, "missing"));
    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));
    verify(connector, never()).open(any(), any(), anyLong());
  }

  @Test void normalisedDuplicateSourceIsRejectedWithZeroScans() throws Exception {
    Context other = new Context(1L, "region-a", "channel-a", 11L);
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_shared", enforced()));
    when(routing.resolve(DATASET, other)).thenReturn(resolution(101L, 201L, "player_shared", enforced()));

    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX), target(101L, 201L, other))))
        .satisfies(thrown -> expectRejection(thrown, Code.DUPLICATE_SOURCE, 1));
    verify(connector, never()).open(any(), any(), anyLong());
    verify(connector, times(2)).capability();
    verify(audit).rejected(any(MultiTargetRejection.class), eq(DATASET));
  }

  @Test void distinctEnforcedConditionsAreNotDuplicates() {
    Context other = new Context(1L, "region-a", "channel-a", 11L);
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_shared",
        List.of(new Filter("server_id", Operator.EQ, "1"))));
    when(routing.resolve(DATASET, other)).thenReturn(resolution(101L, 201L, "player_shared",
        List.of(new Filter("server_id", Operator.EQ, "2"))));

    Plan plan = planner.plan(request(target(100L, 200L, CTX), target(101L, 201L, other)));

    assertThat(plan.targetCount()).isEqualTo(2);
    assertThat(plan.targets().get(1).enforcedFilters()).containsExactly(new Filter("server_id", Operator.EQ, "2"));
  }

  @Test void inValueTextCollisionIsNotADuplicateSource() throws Exception {
    Context other = new Context(1L, "region-a", "channel-a", 11L);
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_shared",
        List.of(new Filter("tag", Operator.IN, List.of("a, b")))));
    when(routing.resolve(DATASET, other)).thenReturn(resolution(101L, 201L, "player_shared",
        List.of(new Filter("tag", Operator.IN, List.of("a", "b")))));

    Plan plan = planner.plan(request(target(100L, 200L, CTX), target(101L, 201L, other)));

    assertThat(plan.targets()).extracting(TargetPlan::ordinal).containsExactly(0, 1);
    assertThat(plan.targets().get(0).enforcedFilters())
        .containsExactly(new Filter("tag", Operator.IN, List.of("a, b")));
    assertThat(plan.targets().get(1).enforcedFilters())
        .containsExactly(new Filter("tag", Operator.IN, List.of("a", "b")));
    verify(connector, never()).open(any(), any(), anyLong());
    verify(audit, never()).rejected(any(), anyLong());
  }

  @Test void separatorAmbiguityCannotMakeDistinctConditionsCollide() throws Exception {
    Context other = new Context(1L, "region-a", "channel-a", 11L);
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_shared",
        List.of(new Filter("a", Operator.EQ, "1, b|EQ|2"))));
    when(routing.resolve(DATASET, other)).thenReturn(resolution(101L, 201L, "player_shared",
        List.of(new Filter("a", Operator.EQ, "1"), new Filter("b", Operator.EQ, "2"))));

    Plan plan = planner.plan(request(target(100L, 200L, CTX), target(101L, 201L, other)));

    assertThat(plan.targetCount()).isEqualTo(2);
    verify(connector, never()).open(any(), any(), anyLong());
  }

  @Test void enforcedInValueOrderDoesNotChangeDuplicateIdentity() throws Exception {
    Context other = new Context(1L, "region-a", "channel-a", 11L);
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_shared",
        List.of(new Filter("tag", Operator.IN, List.of("a", "b")))));
    when(routing.resolve(DATASET, other)).thenReturn(resolution(101L, 201L, "player_shared",
        List.of(new Filter("tag", Operator.IN, List.of("b", "a")))));

    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX), target(101L, 201L, other))))
        .satisfies(thrown -> expectRejection(thrown, Code.DUPLICATE_SOURCE, 1));
    verify(connector, never()).open(any(), any(), anyLong());
  }

  @Test void planSnapshotSurvivesMutationOfOriginalInLists() {
    List<Object> userIn = new ArrayList<>(List.of("x", "y"));
    List<Object> enforcedIn = new ArrayList<>(List.of("zh", "en"));
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200",
        List.of(new Filter("lang", Operator.IN, enforcedIn))));

    Plan plan = planner.plan(new MultiTargetReadRequest(DATASET, List.of(target(100L, 200L, CTX)),
        List.of("player_id"), List.of(new Filter("tag", Operator.IN, userIn)), List.of(), 20));

    userIn.set(0, "mutated");
    userIn.add("extra");
    enforcedIn.set(0, "mutated");
    enforcedIn.clear();

    assertThat(plan.query().filters()).containsExactly(new Filter("tag", Operator.IN, List.of("x", "y")));
    assertThat(plan.targets().get(0).enforcedFilters())
        .containsExactly(new Filter("lang", Operator.IN, List.of("zh", "en")));
    assertThatThrownBy(() -> plan.query().filters().add(new Filter("f", Operator.EQ, "1")))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> writeBack(plan.query().filters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> plan.targets().get(0).enforcedFilters().add(new Filter("f", Operator.EQ, "1")))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> writeBack(plan.targets().get(0).enforcedFilters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test void querySnapshotRecordFreezesValuesItIsGivenDirectly() {
    List<Object> mutable = new ArrayList<>(List.of("x"));
    MultiTargetPlan.QuerySnapshot snapshot = new MultiTargetPlan.QuerySnapshot(List.of("f"),
        List.of(new Filter("tag", Operator.IN, mutable)), List.of(), 5);
    mutable.set(0, "mutated");
    mutable.add("extra");

    assertThat(snapshot.filters()).containsExactly(new Filter("tag", Operator.IN, List.of("x")));
    assertThatThrownBy(() -> writeBack(snapshot.filters().get(0).value()))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @SuppressWarnings("unchecked")
  private static void writeBack(Object value) { ((List<Object>) value).add("write-back"); }

  @Test void unsupportedUserFilterValueShapesAreStableRejectedWithoutLeakingThem() {
    List<Filter> illegal = List.of(
        new Filter("tag", Operator.IN, Map.of("k", "v")),
        new Filter("tag", Operator.IN, Set.of("a")),
        new Filter("tag", Operator.IN, List.of("a", List.of("b"))),
        new Filter("tag", Operator.IN, Arrays.asList("a", null)),
        new Filter("tag", Operator.IN, new Object()));
    for (Filter filter : illegal) {
      MultiTargetReadRequest bad = new MultiTargetReadRequest(DATASET, List.of(target(100L, 200L, CTX)),
          List.of("player_id"), List.of(filter), List.of(), 20);
      assertThatThrownBy(() -> planner.plan(bad))
          .satisfies(thrown -> expectRejection(thrown, Code.REQUEST_INVALID, MultiTargetRejection.NO_TARGET_ORDINAL));
    }
    verifyNoInteractions(routing, catalog, datasetAuthorization);
  }

  @Test void unfreezableEnforcedValueShapeRejectsTheTargetWithoutLeakingIt() throws Exception {
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200",
        List.of(new Filter("lang", Operator.EQ, Set.of("zh")))));

    assertThatThrownBy(() -> planner.plan(request(target(100L, 200L, CTX))))
        .satisfies(thrown -> expectRejection(thrown, Code.CONTRACT_MISMATCH, 0));
    verify(connector, never()).open(any(), any(), anyLong());
    verify(audit).rejected(any(MultiTargetRejection.class), eq(DATASET));
  }

  @Test void rejectionAuditCarriesOnlyAllowedSummary() {
    com.gmweb.service.AuditService auditService = mock(com.gmweb.service.AuditService.class);
    MultiTargetAudit writer = new MultiTargetAudit(auditService);
    MultiTargetRejection rejection = MultiTargetRejection.of(Code.DUPLICATE_SOURCE, "mtp-1", 3, 2);

    writer.rejected(rejection, DATASET);

    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService).record(anyString(), eq("MULTI_TARGET_REJECTED"), eq("7"), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-1,targetCount=3,failedOrdinal=2,"
        + "code=MULTI_TARGET_DUPLICATE_SOURCE,scannedRows=0");
    assertThat(detail.getValue()).doesNotContain("player_s", "gamedb", "zh", "SELECT", "password");
  }

  @Test void planningHoldsNoSessionLeaseOrRowQueryDependency() throws Exception {
    assertThat(Arrays.stream(MultiTargetPlanner.class.getDeclaredFields()).map(field -> field.getType().getSimpleName()))
        .noneMatch(type -> type.contains("Session") || type.contains("Cursor") || type.contains("ConnectorSessions"));
    when(routing.resolve(DATASET, CTX)).thenReturn(resolution(100L, 200L, "player_s200", enforced()));

    planner.plan(request(target(100L, 200L, CTX)));

    verify(connector, times(1)).capability();
    verify(connector, never()).open(any(), any(), anyLong());
  }

  @Test void startedAuditSummaryIsRestrictedToPlanCounters() {
    com.gmweb.service.AuditService auditService = mock(com.gmweb.service.AuditService.class);
    new MultiTargetAudit(auditService).started("mtp-2", DATASET, 4);

    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService).record(anyString(), eq("MULTI_TARGET_STARTED"), eq("7"), detail.capture());
    assertThat(detail.getValue())
        .isEqualTo("planId=mtp-2,targetCount=4,failedOrdinal=-1,code=STARTED,scannedRows=0");
  }
}
