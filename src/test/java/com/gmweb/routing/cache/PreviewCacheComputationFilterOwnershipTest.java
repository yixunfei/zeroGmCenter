package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.jdbc.JdbcConnector;
import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetAuthorization;
import com.gmweb.routing.DatasetCatalogService;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.DatasetRoutingService;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.ScopePolicy;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Decision;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * H07-PREVIEW-CACHE-AEF R2: the executable red/green counterexample for
 * FILTER-VALUE-OWNERSHIP-01. Real begin + real planner + real {@link PreviewCacheKey} +
 * real complete; the only controlled boundary is the source read, whose answer captures the
 * physical filter conditions so the divergence between the key and the source read can be
 * proven without a database. The narrow controls keep legal IN order/duplicates and the
 * IS_NULL/NOT_NULL value-ignoring semantics observable.
 */
class PreviewCacheComputationFilterOwnershipTest {
  private static final Context CONTEXT = new Context(1L, null, null, null);
  private static final Decision BASE = new Decision(true, false, null, null);
  private static final DatasetView DATASET = new DatasetView(7, 1, "players", "Players",
      List.of(new Field("name", ValueType.STRING, true), new Field("secret", ValueType.STRING, true),
          new Field("note", ValueType.STRING, true), new Field("amount", ValueType.DECIMAL, true),
          new Field("nick", ValueType.STRING, true)), 1);
  private static final BindingView BINDING = new BindingView(1, 7, 2, "Source", "game", "players",
      List.of(new FieldMapping("name", "p_name"), new FieldMapping("secret", "p_secret"),
          new FieldMapping("note", "p_note"), new FieldMapping("amount", "p_amount"),
          new FieldMapping("nick", "p_nick")), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null);
  private static final RouteView ROUTE = new RouteView(1, 7, 1, "Default", new ScopePolicy(Map.of()), 100, true, 0);
  private static final Resolution RESOLVED =
      new Resolution("RESOLVED", ROUTE, BINDING, List.of(), List.of(), Map.of());
  /** Fixed rejection message mirrored from the production freeze; carries no value detail. */
  private static final String MUTABLE_SCALAR_MESSAGE = "预览筛选值必须为不可变标量，请使用字符串、布尔或标准数值类型";

  private final DatasetAuthorization authorization = mock(DatasetAuthorization.class);
  private final DatasetRoutingService routing = mock(DatasetRoutingService.class);
  private final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
  private final DatasetCatalogService.ScopedDataset scoped = new DatasetCatalogService.ScopedDataset(
      new Dataset(), new RoutingContextService.Resolved(Map.of(), Map.of()));
  private final DataAccessService access = mock(DataAccessService.class);
  private final FieldPolicyService policies = spy(new FieldPolicyService(null, null, null, event -> {}));
  private final DatasetFieldAccess fieldAccess = new DatasetFieldAccess(policies);
  private final ConnectorCatalog connectors =
      new ConnectorCatalog(List.of(new JdbcConnector(ConnectorType.MYSQL)));
  private final DatasetQueryPlanner planner =
      new DatasetQueryPlanner(authorization, catalog, routing, fieldAccess, connectors);
  private final DatasetResultMapper mapper = new DatasetResultMapper(policies, fieldAccess);
  private final PreviewCacheComputation computation =
      new PreviewCacheComputation(planner, access, mapper, fieldAccess, policies);

  @BeforeEach void arrangeRoutingAndSource() {
    when(authorization.requireForPlan(7, CONTEXT)).thenReturn(scoped);
    when(catalog.view(scoped.dataset())).thenReturn(DATASET);
    when(routing.resolveForPlan(scoped))
        .thenReturn(new DatasetRoutingService.PlannedRoute(RESOLVED, ConnectorType.MYSQL, 10));
    doAnswer(call -> BASE).when(policies).decide(anyString(), anyString(), any());
    when(access.read(eq(2L), any(), eq("reader"))).thenReturn(sourceResult());
  }

  /** The real key a future orchestrator would build from this frame's material. */
  private static PreviewCacheKey keyOf(PreviewRequest request, PreviewCacheComputation.RequestFrame frame) {
    return PreviewCacheKey.canonical(1L, "reader", frame.planA().summary().stamp(), request,
        frame.planA().dataset(), frame.snapshotA());
  }

  private static ReadResult sourceResult() {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("p_name", "ann");
    row.put("p_secret", "s3cr3t");
    row.put("p_amount", new java.math.BigDecimal("1.5"));
    row.put("p_note", "x");
    row.put("p_nick", null);
    return new ReadResult(List.of(), List.of(row), false, "COMPLETE", 0);
  }

  // Main counterexample (red pre-fix, green post-fix): a legal mutable IN candidate list is
  // rewritten after the key was built; the physical source read and the recomputed key must
  // stay aligned with the begin-time candidates, and the shareable classification must never
  // attach a y-condition result to the x-condition key.
  @Test void keySourceReadAndFinalPrepareStayAlignedOnTheBeginTimeInCandidates() {
    List<Object> candidates = new ArrayList<>(List.of("x"));
    var request = new PreviewRequest(CONTEXT, List.of("name", "nick"),
        List.of(new Filter("note", Operator.IN, candidates)), List.of(), 10);
    var frame = computation.begin(7, request, "reader");
    var keyAtBegin = keyOf(frame.request(), frame);
    var immutableControl = new PreviewRequest(CONTEXT, List.of("name", "nick"),
        List.of(new Filter("note", Operator.IN, List.of("x"))), List.of(), 10);
    assertThat(keyAtBegin).isEqualTo(keyOf(immutableControl, frame)); // the key really encodes x

    candidates.set(0, "y"); // the original caller rewrites the list after the key was built
    List<Object> physicalIn = new ArrayList<>();
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(call -> {
      ReadRequest physical = call.getArgument(1);
      for (Filter filter : physical.filters())
        if (filter.operator() == Operator.IN && "p_note".equals(filter.field()))
          ((List<?>) filter.value()).forEach(physicalIn::add);
      return sourceResult();
    });
    var outcome = computation.complete(frame);

    assertThat(physicalIn).containsExactly("x"); // D read the begin-time candidates, not y
    assertThat(keyOf(frame.request(), frame)).isEqualTo(keyAtBegin); // K unchanged by the rewrite
    assertThat(outcome.stamp()).isEqualTo(frame.planA().summary().stamp()); // F same stamp
    assertThat(outcome.classification().storageEligible()).isTrue(); // shareable only under K(x)
    assertThat(outcome.response().rows()).singleElement()
        .satisfies(row -> assertThat(row.get("name")).isEqualTo("ann"));
  }

  // The rewrite path through the frame getter itself: the bound request must never re-expose
  // the caller's mutable candidate list (red pre-fix: the same list object is exposed).
  @Test void frameRequestNeverReexposesTheMutableInCandidates() {
    List<Object> candidates = new ArrayList<>(List.of("x"));
    var request = new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("note", Operator.IN, candidates)), List.of(), 10);
    var frame = computation.begin(7, request, "reader");
    candidates.set(0, "y");
    @SuppressWarnings("unchecked")
    List<Object> exposed = (List<Object>) frame.request().filters().get(0).value();
    assertThatThrownBy(() -> exposed.set(0, "y")).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> exposed.add("z")).isInstanceOf(UnsupportedOperationException.class);
    assertThat(exposed).containsExactly("x"); // the begin-time snapshot, not the rewritten list
    var outcome = computation.complete(frame);
    assertThat(outcome.response().fields()).extracting(Field::name).containsExactly("name");
  }

  // Narrow control: legal IN candidate order and duplicates survive the ownership binding.
  @Test void inCandidateOrderAndDuplicatesSurviveTheFreeze() {
    List<Object> candidates = new ArrayList<>(List.of("a", "a", "b"));
    var request = new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("note", Operator.IN, candidates)), List.of(), 10);
    var frame = computation.begin(7, request, "reader");
    assertThat(frame.request().filters().get(0).value()).isEqualTo(List.of("a", "a", "b"));
    candidates.clear();
    candidates.add("z");
    List<Object> physicalIn = new ArrayList<>();
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(call -> {
      ReadRequest physical = call.getArgument(1);
      for (Filter filter : physical.filters())
        if (filter.operator() == Operator.IN && "p_note".equals(filter.field()))
          ((List<?>) filter.value()).forEach(physicalIn::add);
      return sourceResult();
    });
    var outcome = computation.complete(frame);
    assertThat(physicalIn).containsExactly("a", "a", "b"); // order and duplicates preserved
    assertThat(outcome.response().fields()).extracting(Field::name).containsExactly("name");
  }

  // Narrow control: IS_NULL/NOT_NULL original values are never read or stringified for the
  // freeze (a poison toString proves it), never influence the key, and never re-expose.
  @Test void isNullAndNotNullOriginalValuesAreNeverReadForFreezing() {
    Object poison = new Object() {
      @Override public String toString() { throw new AssertionError("IS_NULL 原值不得被读取或字符串化"); }
    };
    List<Object> mutable = new ArrayList<>(List.of("ignored"));
    var request = new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("note", Operator.IS_NULL, poison),
            new Filter("nick", Operator.NOT_NULL, mutable)), List.of(), 10);
    var frame = computation.begin(7, request, "reader"); // must not throw despite the poison
    assertThat(frame.request().filters().get(0).value()).isNull();
    assertThat(frame.request().filters().get(1).value()).isNull();
    mutable.clear(); // rewriting the ignored original changes nothing
    List<String> physicalPredicates = new ArrayList<>();
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(call -> {
      ReadRequest physical = call.getArgument(1);
      for (Filter filter : physical.filters())
        physicalPredicates.add(filter.operator().name() + ":" + filter.field());
      return sourceResult();
    });
    var outcome = computation.complete(frame);
    assertThat(physicalPredicates).containsExactly("IS_NULL:p_note", "NOT_NULL:p_nick");
    var differentIgnoredValues = new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("note", Operator.IS_NULL, "anything"),
            new Filter("nick", Operator.NOT_NULL, null)), List.of(), 10);
    assertThat(keyOf(frame.request(), frame)).isEqualTo(keyOf(differentIgnoredValues, frame));
    assertThat(outcome.response().rows()).singleElement()
        .satisfies(row -> assertThat(row.get("name")).isEqualTo("ann"));
  }

  // QuerySafety accepts any Number, but a mutable one cannot be safely frozen; the module
  // rejects it explicitly at begin, before any prepare or source read.
  @Test void mutableScalarNumbersAreRejectedAtBeginBeforeAnyPrepare() {
    var scalar = new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("note", Operator.EQ, new AtomicInteger(5))), List.of(), 10);
    assertThatThrownBy(() -> computation.begin(7, scalar, "reader"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(MUTABLE_SCALAR_MESSAGE);
    var candidate = new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("note", Operator.IN, List.of("ok", new AtomicInteger(7)))), List.of(), 10);
    assertThatThrownBy(() -> computation.begin(7, candidate, "reader"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(MUTABLE_SCALAR_MESSAGE);
    verifyNoInteractions(routing, access, catalog, authorization);
  }
}
