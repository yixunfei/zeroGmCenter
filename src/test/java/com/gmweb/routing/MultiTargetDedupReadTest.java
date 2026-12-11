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
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QueryCursor;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
 * The plan-level explicit-key dedup slice of the ORDERED multi-target preview (H05-MULTI-TARGET-READ-DEDUP R1,
 * design r6 §1.3/§3.3/§4). Part A pins the reversible key encoding and the two seen-key caps directly on
 * {@link MultiTargetDedupKeys} (the caps sit above the 200-row scan allowance, so only the state level can prove
 * them); Part B drives the real runner and merge; Part C pins the plan-stage request shape.
 */
class MultiTargetDedupReadTest {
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
  }

  @AfterEach void tearDown() { sessions.shutdown(); SecurityContextHolder.clearContext(); }

  // ------------------------------------------------------------------ shared fixtures

  private static DataSource connection(long version) {
    DataSource source = new DataSource();
    source.setConfigVersion(version);
    source.setEnabled(true);
    return source;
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
            : List.of(new FieldMapping("player_id", KEY_PHYSICAL_1), new FieldMapping("score", SORT_PHYSICAL_1)),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    return new Resolution("RESOLVED", route, binding, List.of(),
        List.of(new Filter("server_id", Operator.EQ, ordinal == 0 ? "1" : "2")),
        Map.of("dataset", DATASET_VERSION, "route", ROUTE_VERSION, "binding", BINDING_VERSION,
            "connection", CONNECTION_VERSION));
  }

  private static ExpectedVersions versions() {
    return new ExpectedVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
  }

  private static MultiTargetReadRequest request(int limit, ReadMode mode, DedupMode dedup, List<String> stableKey,
      List<String> dedupKeys) {
    return new MultiTargetReadRequest(DATASET_ID,
        List.of(new TargetRef(ROUTE_0, BINDING_0, CONTEXT_0, versions()),
            new TargetRef(ROUTE_1, BINDING_1, CONTEXT_1, versions())),
        List.of("player_id"), List.of(), List.of(new Sort("score", false)), limit, mode, dedup, stableKey,
        dedupKeys);
  }

  /**
   * The two-target ORDERED + EXPLICIT_KEY plan with {@code score} as the independent non-null unique stable key and
   * {@code player_id} as the single registered dedup key (H05-DEDUP-DELIVERY-EVIDENCE-01): player_id repeats within
   * one route by design, so the stable key it is never compared against stays a different, always-present column.
   */
  private static Plan dedupPlan(int limit) {
    FrozenVersions versions = new FrozenVersions(DATASET_VERSION, ROUTE_VERSION, BINDING_VERSION, CONNECTION_VERSION);
    BindingView binding0 = new BindingView(BINDING_0, DATASET_ID, CONNECTION_0, "b0", "live", "player_s0",
        List.of(new FieldMapping("player_id", KEY_PHYSICAL_0), new FieldMapping("score", SORT_PHYSICAL_0)),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    BindingView binding1 = new BindingView(BINDING_1, DATASET_ID, CONNECTION_1, "b1", "live", "player_s1",
        List.of(new FieldMapping("player_id", KEY_PHYSICAL_1), new FieldMapping("score", SORT_PHYSICAL_1)),
        List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, BINDING_VERSION, null, null, null);
    TargetPlan target0 = new TargetPlan(0, "t0", ROUTE_0, BINDING_0, CONTEXT_0, "live", "player_s0",
        List.of(new Filter("server_id", Operator.EQ, "1")), versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_0, BINDING_0, CONNECTION_0, versions, POLICY_STAMP, true), binding0);
    TargetPlan target1 = new TargetPlan(1, "t1", ROUTE_1, BINDING_1, CONTEXT_1, "live", "player_s1",
        List.of(new Filter("server_id", Operator.EQ, "2")), versions, POLICY_STAMP, "MYSQL",
        new Dependency(ROUTE_1, BINDING_1, CONNECTION_1, versions, POLICY_STAMP, true), binding1);
    return new Plan("mtp-d1", DATASET_ID, "players", "players", "PLANNED", "ALL_REQUIRED_FAIL_CLOSED",
        new QuerySnapshot(List.of("player_id"), List.of(), List.of(new Sort("score", false)), limit,
            List.of("score"), List.of("player_id")),
        List.of(target0, target1), "digest", Instant.EPOCH, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY);
  }

  private static TargetFieldSets fieldSets0() {
    return TargetFieldSets.of(0, List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0, "server_id"),
        List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0), List.of("player_id", "__gm_target"),
        List.of(SORT_PHYSICAL_0), List.of(SORT_PHYSICAL_0), List.of(KEY_PHYSICAL_0));
  }

  private static TargetFieldSets fieldSets1() {
    return TargetFieldSets.of(1, List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1, "server_id"),
        List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1), List.of("player_id", "__gm_target"),
        List.of(SORT_PHYSICAL_1), List.of(SORT_PHYSICAL_1), List.of(KEY_PHYSICAL_1));
  }

  /**
   * The frozen describe evidence of both targets; the dedup key column is a real returned scalar column and the
   * unique constraint proven for the stable key covers {@code score}, the NOT NULL ordering column.
   */
  private static List<TargetEvidence> evidence() {
    return List.of(
        new TargetEvidence(0, TargetState.DESCRIBED, 1, 0, List.of(
            new ColumnEvidence(0, "player_id", KEY_PHYSICAL_0, ValueType.INTEGER, null, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(0, "score", SORT_PHYSICAL_0, ValueType.INTEGER, null, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(0, null, "server_id", ValueType.INTEGER, null, false, false, Instant.EPOCH,
                CONNECTION_VERSION)),
            List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0, "server_id"), List.of(KEY_PHYSICAL_0, SORT_PHYSICAL_0),
            List.of(SORT_PHYSICAL_0)),
        new TargetEvidence(1, TargetState.DESCRIBED, 1, 0, List.of(
            new ColumnEvidence(1, "player_id", KEY_PHYSICAL_1, ValueType.INTEGER, null, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(1, "score", SORT_PHYSICAL_1, ValueType.INTEGER, null, false, true, Instant.EPOCH,
                CONNECTION_VERSION),
            new ColumnEvidence(1, null, "server_id", ValueType.INTEGER, null, false, false, Instant.EPOCH,
                CONNECTION_VERSION)),
            List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1, "server_id"), List.of(KEY_PHYSICAL_1, SORT_PHYSICAL_1),
            List.of(SORT_PHYSICAL_1)));
  }

  /** Wires the dedup plan, the byte-exact describe outcome and the two real sessions. */
  private void wire(int limit) {
    Plan plan = dedupPlan(limit);
    when(planner.plan(any())).thenReturn(plan);
    doAnswer(invocation -> new MultiTargetDescribeBudget(invocation.getArgument(1, Duration.class),
        MultiTargetReadRunner.RAW_BYTE_POOL, invocation.getArgument(3, AtomicBoolean.class)))
        .when(describer).budget(any(), any(), any(Integer.class), any());
    when(describer.describeForRead(any(), any(), any(), eq(true)))
        .thenReturn(new MultiTargetDescriber.MultiTargetDescribeOutcome(null, null, evidence(), 2,
            List.of(fieldSets0(), fieldSets1()), 2));
  }

  private static Map<String, Object> row(String score, String key, Object scoreValue, Object keyValue) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put(score, scoreValue);
    row.put(key, keyValue);
    return row;
  }

  private static QueryCursor cursorOf(DataConnector.Session session, Object... answers) {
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

  private MultiTargetReadResult run(MultiTargetReadRequest request) {
    return runner.preview(request, Duration.ofSeconds(30), new AtomicBoolean(false));
  }

  // ------------------------------------------------------------------ Part A: encoding and seen-key budget

  private enum Channel { MISSING }

  private static byte[] encode(ValueType type, Object value) {
    Map<String, Object> row = new LinkedHashMap<>();
    if (value != Channel.MISSING) row.put("k", value);
    return MultiTargetDedupKeys.encode(new MultiTargetDedupKeys.TargetKeys(List.of("k"), List.of(type)), row);
  }

  private static byte[] encodePair(String first, String second) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("a", first);
    row.put("b", second);
    return MultiTargetDedupKeys.encode(
        new MultiTargetDedupKeys.TargetKeys(List.of("a", "b"), List.of(ValueType.STRING, ValueType.STRING)), row);
  }

  /** One shared state of a one-target plan whose single key column carries the given admitted type. */
  private static MultiTargetDedupKeys.State state(ValueType type) {
    Plan plan = dedupPlan(200);
    TargetFieldSets sets = TargetFieldSets.of(0, List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0),
        List.of("player_id", "__gm_target"), List.of(), List.of(), List.of(KEY_PHYSICAL_0));
    TargetEvidence evidence = new TargetEvidence(0, TargetState.DESCRIBED, 1, 0, List.of(
        new ColumnEvidence(0, "player_id", KEY_PHYSICAL_0, type, null, false, true, Instant.EPOCH,
            CONNECTION_VERSION)),
        List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0));
    Plan single = new Plan(plan.planId(), plan.datasetId(), plan.datasetKey(), plan.datasetName(), plan.state(),
        plan.completenessRule(), plan.query(), List.of(plan.targets().get(0)), plan.auditDigest(), plan.createdAt(),
        plan.mode(), plan.dedup());
    return MultiTargetDedupKeys.of(single, List.of(sets), List.of(evidence));
  }

  private static Map<String, Object> keyRow(Object value) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put(KEY_PHYSICAL_0, value);
    return row;
  }

  @Test void nullAndMissingKeyColumnsShareTheSingleAbsentEncoding() {
    // M65: a SQL NULL and a missing row mapping are the same ABSENT key (tag 0x00, length 0) - never two keys.
    assertThat(encode(ValueType.STRING, null)).containsExactly(0x00, 0x00, 0x00, 0x00, 0x00);
    assertThat(encode(ValueType.STRING, Channel.MISSING)).isEqualTo(encode(ValueType.STRING, null));
  }

  @Test void emptyStringIsADistinctKeyFromAbsentAndFromBlank() {
    // M65: the empty string keeps its STRING tag with a zero length and stays distinct from ABSENT and from " ".
    assertThat(encode(ValueType.STRING, "")).containsExactly(0x01, 0x00, 0x00, 0x00, 0x00);
    assertThat(encode(ValueType.STRING, "")).isNotEqualTo(encode(ValueType.STRING, null));
    assertThat(encode(ValueType.STRING, "")).isNotEqualTo(encode(ValueType.STRING, " "));
  }

  @Test void lengthPrefixedFieldsNeverCollideAcrossKeyBoundaries() {
    // M63: no separator joining - ("a","bc") and ("ab","c") can never be the same key.
    assertThat(encodePair("a", "bc")).isNotEqualTo(encodePair("ab", "c"));
    assertThat(encodePair("ab", "c")).isEqualTo(encodePair("ab", "c"));
  }

  @Test void stringKeysKeepControlBytesAndMultibyteUtf8Verbatim() {
    // M63/M66: 0x00/0x01/0x1F inside a string and multibyte UTF-8 are payload bytes, never terminators or escapes.
    assertThat(encode(ValueType.STRING, "a\u0000b")).isNotEqualTo(encode(ValueType.STRING, "ab"));
    assertThat(encode(ValueType.STRING, "a\u0001b")).isNotEqualTo(encode(ValueType.STRING, "a\u001fb"));
    byte[] multibyte = encode(ValueType.STRING, "玩家");
    assertThat(multibyte).containsExactly(0x01, 0x00, 0x00, 0x00, 0x06, 0xE7, 0x8E, 0xA9, 0xE5, 0xAE, 0xB6);
  }

  @Test void integerKeysNormalizeToCanonicalDecimalText() {
    // The string channel is normalized through BigInteger: "007" and 7 are one key, "-0" and 0 are one key.
    assertThat(encode(ValueType.INTEGER, "007")).isEqualTo(encode(ValueType.INTEGER, 7L));
    assertThat(encode(ValueType.INTEGER, "-0")).isEqualTo(encode(ValueType.INTEGER, 0));
    assertThat(encode(ValueType.INTEGER, 7)).isNotEqualTo(encode(ValueType.INTEGER, 8));
  }

  @Test void decimalKeysKeepScaleAndUnscaledAndNeverSeeADouble() {
    // M67: 2.5 and 2.50 stay two keys (scale is payload), the string channel keeps its plain form, and a double
    // channel is refused instead of being normalized into somebody else's key.
    assertThat(encode(ValueType.DECIMAL, new BigDecimal("2.5")))
        .isNotEqualTo(encode(ValueType.DECIMAL, new BigDecimal("2.50")));
    assertThat(encode(ValueType.DECIMAL, "2.50")).isEqualTo(encode(ValueType.DECIMAL, new BigDecimal("2.50")));
    assertThat(encode(ValueType.DECIMAL, "0.1"))
        .isNotEqualTo(encode(ValueType.DECIMAL, new BigDecimal("0.1000000000000000055511151231257827021181583404541015625")));
    assertThatThrownBy(() -> encode(ValueType.DECIMAL, Double.valueOf(0.1d)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void booleanDateAndDatetimeKeysUseTheirTypedPayloads() {
    assertThat(encode(ValueType.BOOLEAN, Boolean.TRUE)).containsExactly(0x04, 0x00, 0x00, 0x00, 0x01, 0x01);
    assertThat(encode(ValueType.BOOLEAN, Boolean.TRUE)).isNotEqualTo(encode(ValueType.BOOLEAN, Boolean.FALSE));
    assertThat(encode(ValueType.DATE, LocalDate.of(2026, 10, 1))).isEqualTo(encode(ValueType.DATE, "2026-10-01"));
    Instant moment = Instant.parse("2026-10-01T06:30:00.123Z");
    assertThat(encode(ValueType.DATETIME, moment)).isEqualTo(encode(ValueType.DATETIME, "2026-10-01T06:30:00.123Z"));
    assertThat(encode(ValueType.DATETIME, moment))
        .isNotEqualTo(encode(ValueType.DATETIME, Instant.parse("2026-10-01T06:30:00.124Z")));
  }

  @Test void exactlyTheKeyCountCapIsAdmittedAndOneMoreUniqueKeyFailsWithTheOrdinal() {
    // M68: 4096 distinct keys are the exact fit; key number 4097 is the stable BUDGET rejection at this ordinal.
    MultiTargetDedupKeys.State state = state(ValueType.INTEGER);
    for (int index = 0; index < MultiTargetDedupKeys.MAX_SEEN_KEYS; index++)
      assertThat(state.firstSeen(0, keyRow(index), false)).isTrue();
    assertThat(state.seenKeys()).isEqualTo(MultiTargetDedupKeys.MAX_SEEN_KEYS);
    assertThatThrownBy(() -> state.firstSeen(0, keyRow(MultiTargetDedupKeys.MAX_SEEN_KEYS), false))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.BUDGET);
          assertThat(rejection.failedOrdinal()).isEqualTo(0);
        });
    // A repeated key is never a budget event: it is still just dropped after the cap is full.
    assertThat(state.firstSeen(0, keyRow(0), false)).isFalse();
    assertThat(state.dropped()).isEqualTo(1);
  }

  @Test void exactlyTheKeyByteCapIsAdmittedAndOneMoreByteFailsWithTheOrdinal() {
    // M68: a 307-char key encodes to 312 bytes, so 3360 keys use 1,048,320 bytes; a 251-char key (256 bytes) is
    // the exact fit to 1,048,576 and one further unique key crosses the cap.
    MultiTargetDedupKeys.State state = state(ValueType.STRING);
    for (int index = 0; index < 3360; index++)
      assertThat(state.firstSeen(0, keyRow(String.format("%0307d", index)), false)).isTrue();
    assertThat(state.seenKeyBytes()).isEqualTo(1_048_320L);
    assertThat(state.firstSeen(0, keyRow(String.format("%0251d", 999_999)), false)).isTrue();
    assertThat(state.seenKeyBytes()).isEqualTo(MultiTargetDedupKeys.MAX_SEEN_KEY_BYTES);
    assertThatThrownBy(() -> state.firstSeen(0, keyRow("one-more-byte"), false))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.BUDGET);
          assertThat(rejection.failedOrdinal()).isEqualTo(0);
        });
    assertThat(state.seenKeys()).isEqualTo(3361);
  }

  @Test void aNonScalarOrUnreturnedKeyColumnIsADescribeStageContractMismatch() {
    // The type evidence is the admission gate: ARRAY can never prove an exact key equality, and a predicate-only
    // column was never returned, so both fail before any lease or row query.
    Plan plan = dedupPlan(200);
    TargetFieldSets sets = TargetFieldSets.of(0, List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0),
        List.of("player_id", "__gm_target"), List.of(), List.of(), List.of(KEY_PHYSICAL_0));
    TargetEvidence arrayKey = new TargetEvidence(0, TargetState.DESCRIBED, 1, 0, List.of(
        new ColumnEvidence(0, "player_id", KEY_PHYSICAL_0, ValueType.ARRAY, null, false, true, Instant.EPOCH,
            CONNECTION_VERSION)),
        List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0));
    Plan single = new Plan(plan.planId(), plan.datasetId(), plan.datasetKey(), plan.datasetName(), plan.state(),
        plan.completenessRule(), plan.query(), List.of(plan.targets().get(0)), plan.auditDigest(), plan.createdAt(),
        plan.mode(), plan.dedup());
    assertThatThrownBy(() -> MultiTargetDedupKeys.of(single, List.of(sets), List.of(arrayKey)))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CONTRACT_MISMATCH));
    TargetEvidence unreturned = new TargetEvidence(0, TargetState.DESCRIBED, 1, 0, List.of(
        new ColumnEvidence(0, "player_id", KEY_PHYSICAL_0, ValueType.INTEGER, null, false, false, Instant.EPOCH,
            CONNECTION_VERSION)),
        List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0), List.of(KEY_PHYSICAL_0));
    assertThatThrownBy(() -> MultiTargetDedupKeys.of(single, List.of(sets), List.of(unreturned)))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.CONTRACT_MISMATCH));
  }

  // ------------------------------------------------------------------ Part B: merge, probe and facts

  @Test void unorderedExplicitKeyIsRefusedBeforeAnyPlanDescribeOrLease() {
    // The entry shape check is the zero-lease gate: a keyed UNORDERED request never reaches planner or connector.
    assertThatThrownBy(() -> run(request(2, ReadMode.UNORDERED, DedupMode.EXPLICIT_KEY, null,
        List.of("player_id"))))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.REQUEST_INVALID));
    verify(planner, never()).plan(any());
    verify(describer, never()).describeForRead(any(), any(), any(), eq(true));
    verify(connections, never()).lease(anyLong());
  }

  @Test void duplicateKeysAcrossTargetsAreDroppedRawOnlyAndTheSharedStateWins() throws Exception {
    // M64: one plan-level seen-key state feeds both routes - the second route's copy of key 11 is a raw-only
    // duplicate, never reset per target, never translated, masked or charged against the output window.
    wire(3);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 3, 13), null);
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 11),
        row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 4, 14), null);

    MultiTargetReadResult result = run(request(3, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id")));

    assertThat(ids(result)).containsExactly(11, 13, 14);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isEqualTo(4);
    assertThat(result.outputRows()).isEqualTo(3);
    assertThat(result.dedupKeys()).containsExactly("player_id");
    assertThat(result.seenKeys()).isEqualTo(3);
    // INTEGER keys 11/13/14: 1-byte tag + 4-byte length + 2 payload bytes each.
    assertThat(result.seenKeyBytes()).isEqualTo(21);
    assertThat(result.dedupDropped()).isEqualTo(1);
    assertThat(result.dedupProbeDropped()).isEqualTo(0);
    verify(cursor0, times(3)).next();
    verify(cursor1, times(3)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), eq("7"),
        detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-d1,targetCount=2,failedOrdinal=-1,code=BOUNDED_PREVIEW"
        + ",scannedRows=4,fields=2,uniqueness=2,leaseAttempts=2,dispatches=2,rowQueries=2");
  }

  @Test void aDuplicateProbeRowNeverProvesHasMoreAndTheSearchStaysOnTheSameRoute() throws Exception {
    // M42: after the one committed row the probe of the same single open cursor first meets a repeated key
    // (raw-only, never output, never hasMore) and keeps looking until the first-seen key 12 answers truthfully.
    wire(1);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 2, 11), row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 3, 12), null);
    QueryCursor cursor1 = cursorOf(session1);

    MultiTargetReadResult result = run(request(1, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id")));

    assertThat(ids(result)).containsExactly(11);
    assertThat(result.hasMore()).isTrue();
    assertThat(result.rawRows()).isEqualTo(3);
    assertThat(result.outputRows()).isEqualTo(1);
    assertThat(result.seenKeys()).isEqualTo(2);
    assertThat(result.seenKeyBytes()).isEqualTo(14);
    assertThat(result.dedupDropped()).isEqualTo(0);
    assertThat(result.dedupProbeDropped()).isEqualTo(1);
    // One open, one head lifecycle: the duplicate probe row never caused a second open of the route.
    verify(session0, times(1)).openVerifiedCursor(any(), any(), any(), any());
    verify(cursor0, times(3)).next();
    verify(cursor1, times(1)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
  }

  @Test void aRouteOfOnlyDuplicateProbeRowsIsReallyDrainedAndAnswersNoMore() throws Exception {
    // M42: repeated keys can never stand in for a real next row - the probe consumes the duplicates, reaches the
    // source end and hasMore is false; the drained route is closed exactly once like every other route.
    wire(1);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11),
        row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 2, 11), row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 3, 11), null);
    QueryCursor cursor1 = cursorOf(session1);

    MultiTargetReadResult result = run(request(1, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id")));

    assertThat(ids(result)).containsExactly(11);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.rawRows()).isEqualTo(3);
    assertThat(result.outputRows()).isEqualTo(1);
    assertThat(result.seenKeys()).isEqualTo(1);
    assertThat(result.seenKeyBytes()).isEqualTo(7);
    assertThat(result.dedupProbeDropped()).isEqualTo(2);
    verify(cursor0, times(4)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
  }

  @Test void aScanAllowanceExhaustedByDuplicateProbesFailsWithBudgetInsteadOfClaimingNoMore() throws Exception {
    // H05-DEDUP-PROBE-BUDGET-01: 200 rows of one player_id followed by a different key - the probe allowance runs
    // out exactly when one more scan would still be needed, so the batch ends with the stable BUDGET rejection of
    // route 0 instead of a false hasMore, with every scanned fact and resource kept real (design r6 §3.3).
    wire(1);
    Object[] answers = new Object[MultiTargetReadBudget.RAW_ROWS + 1];
    for (int index = 0; index < MultiTargetReadBudget.RAW_ROWS; index++) {
      answers[index] = row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, index + 1, 11);
    }
    answers[MultiTargetReadBudget.RAW_ROWS] = row(SORT_PHYSICAL_0, KEY_PHYSICAL_0,
        MultiTargetReadBudget.RAW_ROWS + 1, 12);
    QueryCursor cursor0 = cursorOf(session0, answers);
    QueryCursor cursor1 = cursorOf(session1);

    assertThatThrownBy(() -> run(request(1, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id"))))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.BUDGET);
          assertThat(rejection.failedOrdinal()).isEqualTo(0);
        });

    verify(cursor0, times(MultiTargetReadBudget.RAW_ROWS)).next();
    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), detail.capture());
    assertThat(detail.getValue()).isEqualTo("planId=mtp-d1,targetCount=2,failedOrdinal=0,code=MULTI_TARGET_BUDGET"
        + ",scannedRows=" + MultiTargetReadBudget.RAW_ROWS + ",fields=2,uniqueness=2,leaseAttempts=2,dispatches=2"
        + ",rowQueries=2");
  }

  @Test void aPolicyStampChangeAtTheRealMaskCallPointFailsTheKeyedBatchBeforeDelivery() throws Exception {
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

    assertThatThrownBy(() -> run(request(1, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id"))))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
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
    assertThat(detail.getValue()).isEqualTo("planId=mtp-d1,targetCount=2,failedOrdinal=0,code=MULTI_TARGET_REBINDED"
        + ",scannedRows=2,fields=2,uniqueness=2,leaseAttempts=2,dispatches=2,rowQueries=2");
  }

  @Test void aProbeProvedHasMoreStillGoesThroughTheFinalAllDependencyReview() throws Exception {
    // H05-READ-DEPENDENCY-01: route 0 really ends while route 1 keeps a buffered head that proves more rows - the
    // final all-plan dependency review must still run, so the stamp drift seen at route 0's end fails the batch
    // instead of handing out a row generated before the change (design r6 §1.5).
    wire(1);
    QueryCursor cursor0 = mock(QueryCursor.class);
    AtomicInteger index0 = new AtomicInteger();
    when(cursor0.next()).thenAnswer(invocation -> {
      int position = index0.getAndIncrement();
      if (position == 0) return row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11);
      when(results.datasetPolicyStamp(any())).thenReturn("policy-stamp-v2");
      return null;
    });
    doAnswer(invocation -> cursor0).when(session0).openVerifiedCursor(any(), any(), any(), any());
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 21),
        row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 3, 22));

    assertThatThrownBy(() -> run(request(1, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id"))))
        .isInstanceOfSatisfying(MultiTargetRejection.class, rejection -> {
          assertThat(rejection.reason()).isEqualTo(Code.REBINDED);
          assertThat(rejection.failedOrdinal()).isEqualTo(0);
        });

    verify(cursor0, times(1)).close();
    verify(cursor1, times(1)).close();
    verify(lease0, times(1)).close();
    verify(lease1, times(1)).close();
    verify(auditService, never()).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED), anyString(),
        anyString());
    verify(auditService, times(1)).record(anyString(), eq(MultiTargetAudit.ACTION_FAILED), eq("7"), anyString());
  }

  @Test void aFailingSuccessTerminalAuditOfTheKeyedOrderedBranchPropagatesAsItself() throws Exception {
    // H05-READ-AUDIT-02: the success terminal of the keyed ordered branch writes outside the normalization
    // boundary - a real audit store failure escapes as the very same instance, with exactly one success attempt and
    // no second terminal written for the plan (design r6 §1.4).
    wire(1);
    QueryCursor cursor0 = cursorOf(session0, row(SORT_PHYSICAL_0, KEY_PHYSICAL_0, 1, 11));
    QueryCursor cursor1 = cursorOf(session1, row(SORT_PHYSICAL_1, KEY_PHYSICAL_1, 2, 21));
    IllegalStateException auditStoreFailure = new IllegalStateException("controlled audit store failure");
    doThrow(auditStoreFailure).when(auditService).record(anyString(), eq(MultiTargetAudit.ACTION_PREVIEW_FINISHED),
        eq("7"), anyString());

    assertThatThrownBy(() -> run(request(2, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("score"),
        List.of("player_id"))))
        .isSameAs(auditStoreFailure);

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

  // ------------------------------------------------------------------ Part C: plan-stage request shape

  /** A planner with only the collaborators a shape failure or the entry stage can reach. */
  private MultiTargetPlanner shapePlanner(AuthorizationService auth, DatasetCatalogService datasets,
      MultiTargetAudit audit) {
    return new MultiTargetPlanner(auth, null, datasets, null, null, null, null, null, audit);
  }

  private void assertShapeInvalid(MultiTargetReadRequest request) {
    MultiTargetAudit audit = mock(MultiTargetAudit.class);
    MultiTargetPlanner realPlanner = shapePlanner(authorization, catalog, audit);
    assertThatThrownBy(() -> realPlanner.plan(request))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.REQUEST_INVALID));
    verify(catalog, never()).require(anyLong());
  }

  @Test void anEmptyOversizedOrDuplicatedKeySetIsRefusedAtPlanTime() {
    assertShapeInvalid(request(10, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("player_id"), List.of()));
    assertShapeInvalid(request(10, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("player_id"),
        List.of("a", "b", "c", "d")));
    assertShapeInvalid(request(10, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("player_id"),
        List.of("player_id", "player_id")));
    assertShapeInvalid(request(10, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY, List.of("player_id"),
        List.of("player_id", " ")));
  }

  @Test void keysUnderNoneAndExplicitKeyUnderUnorderedAreRefusedAtPlanTime() {
    assertShapeInvalid(request(10, ReadMode.ORDERED, DedupMode.NONE, List.of("player_id"), List.of("player_id")));
    assertShapeInvalid(request(10, ReadMode.UNORDERED, DedupMode.EXPLICIT_KEY, null, List.of("player_id")));
  }

  @Test void aValidOrderedExplicitKeyShapePassesRequestValidation() {
    // The valid shape clears E1 and the entry stage; the next gate (the dataset lookup) is what fails here, which
    // proves the dedup request shape itself was admitted.
    MultiTargetAudit audit = mock(MultiTargetAudit.class);
    AuthorizationService auth = mock(AuthorizationService.class);
    doNothing().when(auth).require(any(), anyString());
    DatasetCatalogService datasets = mock(DatasetCatalogService.class);
    when(datasets.require(DATASET_ID)).thenThrow(new IllegalArgumentException("no such dataset"));
    MultiTargetPlanner realPlanner = shapePlanner(auth, datasets, audit);
    assertThatThrownBy(() -> realPlanner.plan(request(10, ReadMode.ORDERED, DedupMode.EXPLICIT_KEY,
        List.of("player_id"), List.of("player_id"))))
        .isInstanceOfSatisfying(MultiTargetRejection.class,
            rejection -> assertThat(rejection.reason()).isEqualTo(Code.NOT_FOUND));
  }
}


