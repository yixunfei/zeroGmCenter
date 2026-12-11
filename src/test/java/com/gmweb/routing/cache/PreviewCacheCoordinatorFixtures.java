package com.gmweb.routing.cache;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.jdbc.JdbcConnector;
import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetAuthorization;
import com.gmweb.routing.DatasetCatalogService;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.DatasetRoutingService;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.FieldMapping;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Resolution;
import com.gmweb.routing.RoutingContract.RouteView;
import com.gmweb.routing.ScopePolicy;
import com.gmweb.routing.cache.PreviewCacheCoordinator.TestHooks;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Decision;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Shared fixtures for the PreviewCacheCoordinator tests: real canonical keys built through
 * the production key factory, real evidence-bound publications derived from real
 * {@link PreviewCacheComputation} outcomes over the real planner/mapper/codec (only the
 * external boundaries — catalog, routing, connections, the source read — are mocked), a
 * settable monotonic clock and one-shot blocking gates for the package-private TestHooks
 * seam. Not a test class (the name deliberately does not end with "Test").
 */
final class PreviewCacheCoordinatorFixtures {

  static final long TENANT = 1000L;
  static final long OTHER_TENANT = 2000L;
  private static final Decision BASE = new Decision(true, false, null, null);
  private static final Context CONTEXT = new Context(7L, "r1", "c1", 9L);
  /** Binding/route wired so the real planner's stamp equals {@link #stamp()}: route 5, binding 6, source 7. */
  private static final BindingView BINDING = new BindingView(6, 42, 7, "Source", "game", "players",
      List.of(new FieldMapping("name", "p_name")), List.of(), List.of(),
      com.gmweb.routing.RoutingContract.Distribution.DEDICATED_OBJECT, true, 3, null);
  private static final RouteView ROUTE =
      new RouteView(5, 42, 6, "Default", new ScopePolicy(Map.of()), 100, true, 2);
  private static final Resolution RESOLVED = new Resolution("RESOLVED", ROUTE, BINDING,
      List.of(), List.of(), Map.of("dataset", 1L, "route", 2L, "binding", 3L, "connection", 4L));

  private PreviewCacheCoordinatorFixtures() {}

  /** The default resolution the controlled chains resolve through; visible to gate tests. */
  static Resolution resolvedForTest() { return RESOLVED; }

  /** A resolution with the same route/binding but different downstream versions. */
  static Resolution resolvedWithVersionsForTest(Map<String, Long> versions) {
    return new Resolution("RESOLVED", ROUTE, BINDING, List.of(), List.of(), versions);
  }

  /** The same dataset with its fields in a different order: same names, same types, new schema digest. */
  static DatasetView datasetWithReorderedFieldsForTest() {
    List<Field> fields = dataset().fields();
    List<Field> reordered = new ArrayList<>(fields);
    java.util.Collections.swap(reordered, 0, reordered.size() - 1);
    return new DatasetView(42, 1, "players", "Players", reordered, 1L);
  }

  static DatasetView dataset() {
    return new DatasetView(42, 1, "players", "Players", List.of(
        new Field("name", ValueType.STRING, null, true),
        new Field("level", ValueType.INTEGER, null, false),
        new Field("balance", ValueType.DECIMAL, null, true)), 3);
  }

  static PreviewRequest request() {
    return new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 10);
  }

  static ExecutionStamp stamp() {
    return new ExecutionStamp(42, 5, 6, 7,
        new LinkedHashMap<>(Map.of("dataset", 1L, "route", 2L, "binding", 3L, "connection", 4L)));
  }

  static PreviewCachePolicySnapshot snapshot(PreviewRequest target) {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(BASE);
    return PreviewCachePolicySnapshot.capture(dataset(), target, new DatasetFieldAccess(policies), policies);
  }

  /** Real canonical key; subject distinguishes keys, tenant is part of the digest. */
  static PreviewCacheKey key(long tenant, String subject) {
    PreviewRequest request = request();
    return PreviewCacheKey.canonical(tenant, subject, stamp(), request, dataset(), snapshot(request));
  }

  static PreviewCacheKey key(String subject) {
    return key(TENANT, subject);
  }

  /**
   * O1 publication fixture: one real computation over the real planner/mapper/codec whose
   * source row is a single in-domain value with elapsedMs=0 (legal). Its key equals
   * {@code key(subject)} — the same stamp, request, dataset and BASE snapshot material.
   */
  static PreviewCachePublication storeablePublication(String subject) {
    return storeablePublication(TENANT, subject);
  }

  /** O1 for an explicit tenant scope; used to prove cross-tenant candidates are refused. */
  static PreviewCachePublication storeablePublication(long tenant, String subject) {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put("p_name", "玩家甲");
    return publish(tenant, subject, List.of(row), PreviewCacheValueCodec.OutcomeKind.STOREABLE);
  }

  /** O2 publication fixture: 201 in-domain rows exceed the 200-row storage limit. */
  static PreviewCachePublication shareOnlyPublication(String subject) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int i = 0; i < 201; i++) {
      LinkedHashMap<String, Object> row = new LinkedHashMap<>();
      row.put("p_name", "p" + i);
      rows.add(row);
    }
    return publish(TENANT, subject, rows, PreviewCacheValueCodec.OutcomeKind.SHARE_ONLY);
  }

  /** O3 publication fixture: an out-of-domain foreign object must never be shared. */
  static PreviewCachePublication notShareablePublication(String subject) {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put("p_name", new Object());
    return publish(TENANT, subject, List.of(row), PreviewCacheValueCodec.OutcomeKind.NOT_SHAREABLE);
  }

  /**
   * Real-AEF factory: a complete {@link PreviewCacheComputation} (real planner, real mapper,
   * real snapshot capture, real codec freeze) over mocked external boundaries, driven through
   * begin → complete → {@link PreviewCachePublication#fromOutcome}. The source read returns
   * the given rows; the resulting outcome kind is asserted to be the expected one so a
   * fixture drift fails loudly instead of silently weakening a test.
   */
  private static PreviewCachePublication publish(long tenant, String subject,
      List<Map<String, Object>> sourceRows, PreviewCacheValueCodec.OutcomeKind expected) {
    ControlledChain chain = new ControlledChain();
    chain.sourceRows(subject, sourceRows);
    PreviewCacheComputation.RequestFrame frame = chain.computation.begin(42L, request(), subject);
    PreviewCacheComputation.Outcome outcome = chain.computation.complete(frame);
    PreviewCachePublication publication = PreviewCachePublication.fromOutcome(tenant, subject, outcome);
    if (publication.kind() != expected) {
      throw new AssertionError("fixture must classify as " + expected + " but was " + publication.kind());
    }
    return publication;
  }

  /**
   * A real computation chain whose downstream boundaries are all controllable: real planner,
   * real mapper, real snapshot capture, real codec and a real {@link PreviewCacheComputation},
   * over Mockito mocks for authorization/catalog/routing/connections and a spy policy service
   * whose {@code decide} returns {@link #BASE} by default. The source read returns whatever
   * {@link #sourceRows} last installed. Tests re-stub any boundary to change behavior between
   * the A/E/F frames and a frame-B recheck.
   */
  static final class ControlledChain {
    final DatasetAuthorization authorization = mock(DatasetAuthorization.class);
    final DatasetRoutingService routing = mock(DatasetRoutingService.class);
    final DatasetCatalogService catalog = mock(DatasetCatalogService.class);
    final DataAccessService access = mock(DataAccessService.class);
    final FieldPolicyService policies = spy(new FieldPolicyService(null, null, null, event -> {}));
    final DatasetFieldAccess fieldAccess = new DatasetFieldAccess(policies);
    final DatasetQueryPlanner planner;
    final DatasetResultMapper mapper;
    final PreviewCacheComputation computation;
    final Dataset domain = new Dataset();
    final DatasetCatalogService.ScopedDataset scoped = new DatasetCatalogService.ScopedDataset(
        domain, new RoutingContextService.Resolved(Map.of(), Map.of()));
    private final ConnectorType sourceType;

    ControlledChain() {
      this(ConnectorType.MYSQL);
    }

    ControlledChain(ConnectorType type) {
      sourceType = type;
      var connector = type == ConnectorType.ELASTICSEARCH
          ? new com.gmweb.datasource.elastic.ElasticsearchConnector() : new JdbcConnector(type);
      planner = new DatasetQueryPlanner(authorization, catalog, routing, fieldAccess,
          new ConnectorCatalog(List.of(connector)));
      mapper = new DatasetResultMapper(policies, fieldAccess);
      computation = new PreviewCacheComputation(planner, access, mapper, fieldAccess, policies);
      when(authorization.requireForPlan(42L, CONTEXT)).thenReturn(scoped);
      when(catalog.view(domain)).thenReturn(dataset());
      when(routing.resolveForPlan(scoped)).thenReturn(planned(RESOLVED));
      doAnswer(call -> BASE).when(policies).decide(anyString(), anyString(), any());
      doReturn(Map.of("name", BASE)).when(policies).decideViews("dataset:42", Set.of("name"));
      if (type == ConnectorType.ELASTICSEARCH)
        doReturn(false).when(policies).hasEnabledPolicy(anyString(), any());
    }

    DatasetRoutingService.PlannedRoute planned(Resolution resolution) {
      return new DatasetRoutingService.PlannedRoute(resolution, sourceType, 10);
    }

    /** Installs the rows the source read will return for the given actor. */
    void sourceRows(String subject, List<Map<String, Object>> rows) {
      when(access.read(eq(7L), any(), eq(subject)))
          .thenReturn(new ReadResult(List.of(), new ArrayList<>(rows), false, "COMPLETE", 0L));
    }

    /** Drives begin → complete for one actor and returns the outcome. */
    PreviewCacheComputation.Outcome compute(String subject) {
      PreviewCacheComputation.RequestFrame frame = computation.begin(42L, request(), subject);
      return computation.complete(frame);
    }

    /** Drives begin → complete → fromOutcome for one actor. */
    PreviewCachePublication publish(long tenant, String subject) {
      return PreviewCachePublication.fromOutcome(tenant, subject, compute(subject));
    }
  }

  /** Settable monotonic millisecond clock for sleep-free TTL boundary tests. */
  static final class MutableClock implements LongSupplier {
    private long now;

    MutableClock(long now) { this.now = now; }

    @Override
    public long getAsLong() { return now; }

    void set(long value) { now = value; }

    void advanceMillis(long delta) { now += delta; }
  }

  /**
   * One-shot blocking gate: the first invocation of {@link #await()} reports {@code entered}
   * and then blocks until {@link #open()}; later invocations pass through. All waits are
   * bounded; a broken gate fails the test instead of hanging it.
   */
  static final class BlockingGate {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch open = new CountDownLatch(1);
    private final AtomicBoolean armed = new AtomicBoolean(true);

    void await() {
      if (!armed.compareAndSet(true, false)) {
        return;
      }
      entered.countDown();
      try {
        if (!open.await(10, TimeUnit.SECONDS)) {
          throw new AssertionError("test gate was never opened");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("test gate wait interrupted", interrupted);
      }
    }

    void awaitEntered() {
      try {
        if (!entered.await(10, TimeUnit.SECONDS)) {
          throw new AssertionError("gated call never arrived");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("waiting for the gated call was interrupted", interrupted);
      }
    }

    void open() { open.countDown(); }
  }

  /** TestHooks wiring: optional one-shot gates on either seam point. */
  static final class GatedHooks implements TestHooks {
    private final BlockingGate wakeup;
    private final BlockingGate adjudication;

    GatedHooks(BlockingGate wakeup, BlockingGate adjudication) {
      this.wakeup = wakeup;
      this.adjudication = adjudication;
    }

    static GatedHooks onWakeup(BlockingGate gate) { return new GatedHooks(gate, null); }

    static GatedHooks onAdjudication(BlockingGate gate) { return new GatedHooks(null, gate); }

    @Override
    public void beforeWakeupCountDown() {
      if (wakeup != null) wakeup.await();
    }

    @Override
    public void beforeAwaitAdjudication() {
      if (adjudication != null) adjudication.await();
    }
  }
}
