package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorSessions.Lease;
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
import com.gmweb.datasource.UniqueKeyEvidence;
import com.gmweb.model.DataSource;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ExpectedVersions;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.PlanState;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetFieldSets.TargetFieldSets;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * ORDERED describe admission of the multi-target preflight (H05-MULTI-TARGET-READ-ORDERED R1, design r6 §1.2/§3.2):
 * one fields call plus at most one read-only uniqueness evidence query per target, exact column-set equality of a
 * non-null PRIMARY KEY or UNIQUE constraint with the registered stable key mapped through that target's own binding,
 * and the three field sets handed to the row read. Every session answer is a stub; these tests never claim a real
 * database, a real {@code information_schema} read or a real {@code ResultSetMetaData}.
 */
class MultiTargetOrderedAdmissionTest {
  private static final long DATASET = 7L;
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
    MultiTargetPlanner planner = new MultiTargetPlanner(authorization, datasetAuthorization, catalog, routing,
        fieldPolicy, connections, connectors, results, audit);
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

  // ------------------------------------------------------------------ fixtures

  private static ExpectedVersions versions() { return new ExpectedVersions(DATASET, 1L, 2L, 50L); }

  private static List<FieldMapping> mapping(String... pairs) {
    List<FieldMapping> mapping = new ArrayList<>();
    for (int index = 0; index < pairs.length; index += 2)
      mapping.add(new FieldMapping(pairs[index], pairs[index + 1]));
    return mapping;
  }

  private static Resolution resolution(long routeId, long bindingId, String object, List<FieldMapping> mapping) {
    RouteView route = new RouteView(routeId, DATASET, bindingId, "route-" + routeId, null, 0, true, 1L);
    BindingView binding = new BindingView(bindingId, DATASET, 50L, "source", "gamedb", object, mapping, List.of(),
        List.of(), Distribution.DEDICATED_OBJECT, true, 2L, null, null, null);
    return new Resolution("RESOLVED", route, binding, List.of(), List.of(),
        Map.of("dataset", 7L, "route", 1L, "binding", 2L, "connection", 50L));
  }

  /** Two targets with different physical mappings; the stable key is the explicitly registered logical field. */
  private void resolveTwoTargets() {
    when(routing.resolve(DATASET, CTX_A)).thenReturn(resolution(100L, 200L, "player_s200",
        mapping("player_id", "pid_a", "score", "score_a", "revision", "revision_a")));
    when(routing.resolve(DATASET, CTX_B)).thenReturn(resolution(101L, 201L, "player_s201",
        mapping("player_id", "pid_b", "score", "score_b", "revision", "revision_b")));
  }

  private static MultiTargetReadRequest ordered(List<String> stableKey) {
    return new MultiTargetReadRequest(DATASET,
        List.of(new TargetRef(100L, 200L, CTX_A, versions()), new TargetRef(101L, 201L, CTX_B, versions())),
        List.of("score"), List.of(), List.of(), 20, ReadMode.ORDERED, DedupMode.NONE, stableKey);
  }

  private static Field column(String name, ValueType type, boolean nullable) {
    return new Field(name, type, null, nullable);
  }

  private static UniqueKeyEvidence unique(String name, UniqueKeyEvidence.Kind kind, boolean nullable,
      String... columns) {
    List<UniqueKeyEvidence.Column> members = new ArrayList<>();
    for (String column : columns) members.add(new UniqueKeyEvidence.Column(column, nullable));
    return new UniqueKeyEvidence(name, kind, members);
  }

  /** One fields answer and one uniqueness answer per target, in request order; an empty list means "no evidence". */
  private void answer(List<List<Field>> fields, List<List<UniqueKeyEvidence>> keys) throws Exception {
    when(session.fields(eq("gamedb"), anyString()))
        .thenAnswer(invocation -> "player_s200".equals(invocation.getArgument(1)) ? fields.get(0) : fields.get(1));
    when(session.uniqueKeys(eq("gamedb"), anyString()))
        .thenAnswer(invocation -> "player_s200".equals(invocation.getArgument(1)) ? keys.get(0) : keys.get(1));
  }

  private static List<Field> bothColumns(String key, boolean keyNullable) {
    return List.of(column(key, ValueType.INTEGER, keyNullable), column("score", ValueType.INTEGER, true));
  }

  /**
   * The fields answer of one target in the requested order of {@link #ordered(List)}: the projection {@code score}
   * first and then the stable key columns, all with this target's own physical names. The enforced
   * {@code server_id} condition is appended because it belongs to the compile set of every target.
   */
  private static List<Field> targetColumns(String key, String score, boolean keyNullable, String... extraKeys) {
    List<Field> fields = new ArrayList<>();
    fields.add(column(score, ValueType.INTEGER, true));
    fields.add(column(key, ValueType.INTEGER, keyNullable));
    for (String extra : extraKeys) fields.add(column(extra, ValueType.INTEGER, false));
    fields.add(column("server_id", ValueType.INTEGER, false));
    return List.copyOf(fields);
  }
  private static void expectRejection(Throwable thrown, Code code, int ordinal) {
    assertThat(thrown).isInstanceOf(MultiTargetRejection.class);
    MultiTargetRejection rejection = (MultiTargetRejection) thrown;
    assertThat(rejection.code()).isEqualTo(code.code());
    assertThat(rejection.failedOrdinal()).isEqualTo(ordinal);
    assertThat(rejection.getMessage()).isEqualTo(code.message());
  }

  /**
   * The ORDERED describe of one request: the planner builds the plan from that very request (like the production
   * entry does) and the describer consumes it with the ORDERED-capable variant. A refusal is re-thrown as the stable
   * rejection the production read entry would raise, so a test can assert its code and ordinal directly.
   */
  private MultiTargetDescriber.MultiTargetDescribeOutcome describe(MultiTargetReadRequest request) {
    Plan plan = planner().plan(request);
    MultiTargetDescriber.MultiTargetDescribeOutcome outcome = describer.describeForRead(request, plan, budget(), true);
    if (outcome.failed()) throw outcome.failure();
    return outcome;
  }

  /** The refused outcome of one request, for the tests that assert the terminal audit of a stable refusal. */
  private MultiTargetDescriber.MultiTargetDescribeOutcome refusal(MultiTargetReadRequest request) {
    Plan plan = planner().plan(request);
    MultiTargetDescriber.MultiTargetDescribeOutcome outcome = describer.describeForRead(request, plan, budget(), true);
    assertThat(outcome.failed()).isTrue();
    return outcome;
  }

  private MultiTargetPlanner planner() {
    return new MultiTargetPlanner(authorization, datasetAuthorization, catalog, routing, fieldPolicy, connections,
        connectors, results, audit);
  }

  // ------------------------------------------------------------------ admission

  @Test void anExactlyMatchingNonNullUniqueConstraintAdmitsTheStableKeyOfEveryTarget() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", false), targetColumns("pid_b", "score_b", false)),
        List.of(List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_a")),
            List.of(unique("uq_pid", UniqueKeyEvidence.Kind.UNIQUE, false, "pid_b"))));

    var outcome = describe(ordered(List.of("player_id")));

    assertThat(outcome.failed()).isFalse();
    assertThat(outcome.uniquenessCalls()).isEqualTo(2);
    assertThat(outcome.evidence().get(0).uniqueKeyColumns()).containsExactly("pid_a");
    assertThat(outcome.evidence().get(1).uniqueKeyColumns()).containsExactly("pid_b");
    // One fields call and one uniqueness query per target, on the connection the plan already resolved.
    verify(session, times(1)).fields("gamedb", "player_s200");
    verify(session, times(1)).fields("gamedb", "player_s201");
    verify(session, times(1)).uniqueKeys("gamedb", "player_s200");
    verify(session, times(1)).uniqueKeys("gamedb", "player_s201");
    verify(session, never()).openVerifiedCursor(any(), any(), any(), any());
    verify(lease, times(2)).close();
  }

  @Test void aCompositeConstraintThatMerelyContainsTheStableKeyIsRefused() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", false, "revision_a"),
            targetColumns("pid_b", "score_b", false, "revision_b")),
        List.of(List.of(unique("uq_pid_rev", UniqueKeyEvidence.Kind.UNIQUE, false, "pid_a", "revision_a")),
            List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_b"))));

    assertThatThrownBy(() -> describe(ordered(List.of("player_id"))))
        .satisfies(thrown -> expectRejection(thrown, Code.STABLE_KEY_NOT_UNIQUE, 0));

    verify(session, never()).openVerifiedCursor(any(), any(), any(), any());
    // Only the first target's lease was really taken before the composite constraint of that target refused it.
    verify(lease, times(1)).close();
  }

  @Test void anExactCompositeConstraintPassesAndAPrefixConstraintDoesNot() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", false, "revision_a"),
            targetColumns("pid_b", "score_b", false, "revision_b")),
        List.of(List.of(unique("uq_pid_rev", UniqueKeyEvidence.Kind.UNIQUE, false, "pid_a", "revision_a")),
            List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_b", "revision_b"))));

    var exact = describe(ordered(List.of("player_id", "revision")));

    assertThat(exact.failed()).isFalse();
    assertThat(exact.evidence().get(0).uniqueKeyColumns()).containsExactly("pid_a", "revision_a");
    // The same evidence cannot admit the single-column key: [pid] is a strict prefix of UNIQUE(pid, revision).
    assertThatThrownBy(() -> describe(ordered(List.of("player_id"))))
        .satisfies(thrown -> expectRejection(thrown, Code.STABLE_KEY_NOT_UNIQUE, 0));
  }

  @Test void aNullableConstraintMemberOrMissingEvidenceIsRefused() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", true), targetColumns("pid_b", "score_b", false)),
        List.of(List.of(unique("uq_pid", UniqueKeyEvidence.Kind.UNIQUE, true, "pid_a")),
            List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_b"))));

    assertThat(refusal(ordered(List.of("player_id"))).failure().reason()).isEqualTo(Code.STABLE_KEY_NOT_UNIQUE);

    // A connector that proves no uniqueness at all is the same stable refusal, never an unordered read.
    answer(List.of(targetColumns("pid_a", "score_a", false), targetColumns("pid_b", "score_b", false)),
        List.of(List.of(), List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_b"))));
    assertThat(refusal(ordered(List.of("player_id"))).failure().reason()).isEqualTo(Code.STABLE_KEY_NOT_UNIQUE);
    verify(session, never()).openVerifiedCursor(any(), any(), any(), any());
  }

  @Test void aNullableConstraintThatAlsoSpansOtherColumnsIsStillNoEvidence() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", false), targetColumns("pid_b", "score_b", false)),
        List.of(List.of(unique("uq_pid_extra", UniqueKeyEvidence.Kind.UNIQUE, false, "pid_a", "revision_a")),
            List.of(unique("uq_pid_nullable", UniqueKeyEvidence.Kind.UNIQUE, true, "pid_b"))));

    assertThat(refusal(ordered(List.of("player_id"))).failure().reason()).isEqualTo(Code.STABLE_KEY_NOT_UNIQUE);
  }

  @Test void everyTargetIsComparedThroughItsOwnMapping() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", false), targetColumns("pid_b", "score_b", false)),
        List.of(List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_a")),
            List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_a"))));

    // Target 1 maps the stable key to pid_b; a constraint listing the other target's physical column proves nothing.
    assertThatThrownBy(() -> describe(ordered(List.of("player_id"))))
        .satisfies(thrown -> expectRejection(thrown, Code.STABLE_KEY_NOT_UNIQUE, 1));
    answer(List.of(targetColumns("pid_a", "score_a", false), targetColumns("pid_b", "score_b", false)),
        List.of(List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_a")),
            List.of(unique("PRIMARY", UniqueKeyEvidence.Kind.PRIMARY, false, "pid_b"))));
    var outcome = describe(ordered(List.of("player_id")));
    assertThat(outcome.failed()).isFalse();
    assertThat(outcome.evidence().get(1).uniqueKeyColumns()).containsExactly("pid_b");
  }

  @Test void anUnprojectedStableKeyStillEntersTheResultVerificationSetAndNotTheLogicalOutput() throws Exception {
    resolveTwoTargets();
    answer(List.of(targetColumns("pid_a", "score_a", false, "revision_a"),
            targetColumns("pid_b", "score_b", false, "revision_b")),
        List.of(List.of(unique("uq_pid_score", UniqueKeyEvidence.Kind.UNIQUE, false, "pid_a", "score_a")),
            List.of(unique("uq_pid_score_b", UniqueKeyEvidence.Kind.UNIQUE, false, "pid_b", "score_b"))));

    var outcome = describe(ordered(List.of("player_id", "score")));
    TargetFieldSets first = outcome.fieldSets().get(0);

    assertThat(first.compileFields()).containsExactly("score_a", "pid_a");
    assertThat(first.expectedResultFields()).containsExactly("score_a", "pid_a");
    assertThat(first.stableKeyPhysical()).containsExactly("pid_a", "score_a");
    assertThat(outcome.result().logicalOutput()).containsExactly("score", "__gm_target");
    assertThat(outcome.result().targets().get(0).uniqueKeyColumns()).containsExactly("pid_a", "score_a");
  }

  @Test void aStableKeyFieldWithoutASearchDecisionIsRefusedBeforeAnyExternalCall() throws Exception {
    resolveTwoTargets();
    // The planner's shared field gate is the ORDENED-capable five-argument variant; a stable key without SEARCH is
    // refused there, so no lease, no fields call, no uniqueness evidence and no STARTED record can exist.
    doThrow(new AccessDeniedException("no SEARCH"))
        .when(fieldPolicy).require(anyLong(), anyList(), anyList(), anyList(), anyList());

    assertThatThrownBy(() -> describe(ordered(List.of("player_id"))))
        .satisfies(thrown -> expectRejection(thrown, Code.FORBIDDEN, MultiTargetRejection.NO_TARGET_ORDINAL));

    verify(connections, never()).lease(anyLong());
    verify(session, never()).fields(anyString(), anyString());
    verify(session, never()).uniqueKeys(anyString(), anyString());
    verify(audit, never()).started(anyString(), anyLong(), anyInt());
  }

  @Test void aConnectorWithoutUniquenessEvidenceAtAllIsNeverReadAsUnordered() throws Exception {
    resolveTwoTargets();
    when(session.fields(eq("gamedb"), anyString()))
        .thenAnswer(invocation -> targetColumns("player_s200".equals(invocation.getArgument(1)) ? "pid_a" : "pid_b",
            "player_s200".equals(invocation.getArgument(1)) ? "score_a" : "score_b", false));
    // The default Session.uniqueKeys is the capability boundary of every connector that cannot prove uniqueness.
    when(session.uniqueKeys(eq("gamedb"), anyString()))
        .thenThrow(new UnsupportedOperationException("此来源不支持稳定键唯一性证据"));

    assertThatThrownBy(() -> describe(ordered(List.of("player_id"))))
        .satisfies(thrown -> expectRejection(thrown, Code.STABLE_KEY_NOT_UNIQUE, 0));

    verify(session, never()).openVerifiedCursor(any(), any(), any(), any());
    // The shared describe core writes STARTED only; the single terminal record belongs to the caller (the read
    // entry), which the runner tests cover.
    verify(audit, times(1)).started(anyString(), eq(DATASET), eq(2));
    verify(audit, never()).terminal(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString(), anyInt());
  }

  // ------------------------------------------------------------------ plan and budget helpers

  private MultiTargetDescribeBudget budget() {
    return new MultiTargetDescribeBudget(Duration.ofSeconds(30), MultiTargetDescribeBudget.PREVIEW_RAW_BYTES,
        new AtomicBoolean(false));
  }
}
