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

/** Independent V02: extensible JDK Number subclasses must not escape ownership binding. */
class PreviewCacheComputationReviewV02Test {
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

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void mutableJdkNumberSubclassCannotDriftAfterKey(boolean decimal, boolean in) {
    var dec = new MutableDecimal();
    var integer = new MutableInteger();
    Number value = decimal ? dec : integer;
    var request = numericRequest(value, in);
    PreviewCacheComputation.RequestFrame frame;
    try {
      frame = computation.begin(7, request, "reader");
    } catch (IllegalArgumentException rejected) {
      assertThat(rejected).hasMessage(MUTABLE_SCALAR_MESSAGE);
      verifyNoInteractions(routing, access, catalog, authorization);
      return; // R2 explicitly permits early rejection before prepare.
    }
    var keyAtBegin = keyOf(frame.request(), frame);
    assertThat(keyAtBegin).isEqualTo(keyOf(numericRequest(new java.math.BigDecimal("1"), in), frame));
    dec.text = "2";
    integer.text = "2"; // original owner mutates after A/K and before D.
    List<Object> physicalValues = new ArrayList<>();
    when(access.read(eq(2L), any(), eq("reader"))).thenAnswer(call -> {
      ReadRequest physical = call.getArgument(1);
      Filter filter = physical.filters().get(0);
      Object raw = in ? ((List<?>) filter.value()).get(0) : filter.value();
      // The same real normalization used by JdbcQueryCompiler.predicate, no database needed.
      physicalValues.add(com.gmweb.datasource.QuerySafety.value(
          new Field("p_amount", ValueType.DECIMAL, true), raw));
      return sourceResult();
    });
    var outcome = computation.complete(frame);
    assertThat(outcome.stamp()).isEqualTo(frame.planA().summary().stamp());
    assertThat(outcome.classification().storageEligible()).isTrue();
    verify(access).read(eq(2L), same(frame.planA().physical()), eq("reader"));
    assertThat(physicalValues).as("D must retain K(1) input after original value changes to 2")
        .containsExactly(new java.math.BigDecimal("1"));
    assertThat(keyOf(frame.request(), frame)).isEqualTo(keyAtBegin);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void exactJdkNumbersRemainSupported(boolean decimal, boolean in) {
    Number value = decimal ? new java.math.BigDecimal("1") : new java.math.BigInteger("1");
    var frame = computation.begin(7, numericRequest(value, in), "reader");
    var key = keyOf(frame.request(), frame);
    var outcome = computation.complete(frame);
    assertThat(outcome.classification().storageEligible()).isTrue();
    assertThat(keyOf(frame.request(), frame)).isEqualTo(key);
    verify(access).read(eq(2L), same(frame.planA().physical()), eq("reader"));
  }

  private static PreviewRequest numericRequest(Number value, boolean in) {
    return new PreviewRequest(CONTEXT, List.of("name"),
        List.of(new Filter("amount", in ? Operator.IN : Operator.EQ, in ? List.of(value) : value)),
        List.of(), 10);
  }

  private static final class MutableDecimal extends java.math.BigDecimal {
    private String text = "1";
    private MutableDecimal() { super("1"); }
    @Override public String toString() { return text; }
  }

  private static final class MutableInteger extends java.math.BigInteger {
    private String text = "1";
    private MutableInteger() { super("1"); }
    @Override public String toString() { return text; }
  }
}
