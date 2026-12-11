package com.gmweb.routing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * H07-PREVIEW-CACHE-MAPPER R1: the snapshot entry consumes the VIEW decisions of the passed
 * snapshot only. Snapshots come from the real {@link PreviewCachePolicySnapshot#capture}; policy
 * decisions are stubbed on a spy so the real {@link FieldPolicyService#mask} still runs.
 */
class DatasetResultMapperSnapshotTest {
  private static final Context CONTEXT = new Context(1L, null, null, null);
  private static final Decision BASE = new Decision(true, false, null, null);
  private final FieldPolicyService policies = spy(new FieldPolicyService(null, null, null, event -> {}));
  private final DatasetFieldAccess access = new DatasetFieldAccess(policies);
  private final DatasetResultMapper mapper = new DatasetResultMapper(policies, access);

  private void stubViews(Map<String, Decision> views) { stubDecisions(views, Map.of()); }

  private void stubDecisions(Map<String, Decision> views, Map<String, Decision> searches) {
    doAnswer(call -> {
      String field = call.getArgument(1);
      return call.getArgument(2) == Action.VIEW ? views.getOrDefault(field, BASE) : searches.getOrDefault(field, BASE);
    }).when(policies).decide(anyString(), anyString(), any());
  }

  private static DatasetView dataset(Field... fields) {
    return new DatasetView(7, 1, "players", "Players", List.of(fields), 1);
  }

  private static BindingView binding(FieldMapping... mappings) {
    return new BindingView(1, 7, 1, "Source", "game", "players", List.of(mappings), List.of(), List.of(),
        Distribution.DEDICATED_OBJECT, true, 0, null);
  }

  private static DatasetQueryPlanner.Prepared plan(DatasetView dataset, BindingView binding) {
    return new DatasetQueryPlanner.Prepared(dataset, null, binding, null);
  }

  private static PreviewRequest request(List<String> fields) {
    return new PreviewRequest(CONTEXT, fields, List.of(), List.of(), 10);
  }

  private PreviewCachePolicySnapshot capture(DatasetView dataset, PreviewRequest request) {
    return PreviewCachePolicySnapshot.capture(dataset, request, access, policies);
  }

  private static ReadResult source(List<Map<String, Object>> rows) {
    return new ReadResult(List.of(), rows, false, "COMPLETE", 0);
  }

  @Test
  void mappingConsumesThePassedSnapshotEvenAfterThePolicyChangesAndNeverReDecides() {
    var dataset = dataset(new Field("name", ValueType.STRING, true), new Field("secret", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("name", "p_name"), new FieldMapping("secret", "p_secret")));
    var request = request(List.of("name", "secret"));
    stubViews(Map.of("secret", new Decision(true, true, "FULL", "PII")));
    var s1 = capture(dataset, request);

    // The controlled policy flips to S2 (secret denied) after S1 was captured.
    stubViews(Map.of("secret", new Decision(false, false, null, "revoked")));
    clearInvocations(policies);

    var mapped = mapper.map(plan, request, source(List.of(Map.of("p_name", "ann", "p_secret", "s3cr3t"))), s1);
    assertThat(mapped.rows()).singleElement().satisfies(row ->
        assertThat(row).containsExactly(entry("name", "ann"), entry("secret", "[REDACTED]")));
    assertThat(mapped.fields()).extracting(Field::name).containsExactly("name", "secret");
    verify(policies, never()).decide(anyString(), anyString(), any()); // no decide/capture/visible while mapping
    verify(policies).mask("s3cr3t", "FULL"); // real mask ran per S1
    verifyNoMoreInteractions(policies);

    var s2 = capture(dataset, request); // a fresh capture sees S2
    clearInvocations(policies);
    var remapped = mapper.map(plan, request, source(List.of(Map.of("p_name", "ann", "p_secret", "s3cr3t"))), s2);
    assertThat(remapped.rows()).singleElement().satisfies(row -> assertThat(row).containsExactly(entry("name", "ann")));
    assertThat(remapped.fields()).extracting(Field::name).containsExactly("name");
    verify(policies, never()).decide(anyString(), anyString(), any());
    verifyNoMoreInteractions(policies);
  }

  @Test
  void streamProjectionUsesTheSameCapturedViewForColumnsAndRows() {
    var dataset = dataset(new Field("name", ValueType.STRING, true),
        new Field("secret", ValueType.STRING, true), new Field("internal", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("name", "p_name"),
        new FieldMapping("secret", "p_secret"), new FieldMapping("internal", "p_internal")));
    var request = request(List.of("name", "secret", "internal"));
    stubViews(Map.of("secret", new Decision(true, true, "FULL", "PII"),
        "internal", new Decision(false, false, null, "revoked")));
    var snapshot = mapper.policySnapshot(plan);
    stubViews(Map.of());
    clearInvocations(policies);

    var projected = mapper.projectBatch(plan, request,
        List.of(Map.of("p_name", "sample", "p_secret", "hide", "p_internal", "excluded")), snapshot);
    assertThat(projected.fields()).extracting(Field::name).containsExactly("name", "secret");
    assertThat(projected.rows()).containsExactly(Map.of("name", "sample", "secret", "[REDACTED]"));
    verify(policies, never()).decide(anyString(), anyString(), any());
    verify(policies).mask("hide", "FULL");
  }

  @Test
  void requestOrderPhysicalMappingAllowDenyAndFilterSortOnlyFieldsFollowOnlyViewEvidence() {
    var dataset = dataset(new Field("c", ValueType.STRING, "VARCHAR(64)", false),
        new Field("a", ValueType.STRING, true), new Field("b", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("b", "pb"), new FieldMapping("c", "pc"), new FieldMapping("a", "pa")));
    var request = new PreviewRequest(CONTEXT, List.of("c", "a", "b"),
        List.of(new Filter("f", Operator.EQ, "x")), List.of(new Sort("s", true)), 10);
    stubDecisions(Map.of(
        "c", new Decision(true, true, "FULL", "PII"),
        "b", new Decision(false, false, null, "denied"),
        "f", new Decision(false, false, null, "denied"), // filter-only VIEW deny never reaches the output
        "s", new Decision(false, false, null, "denied")), // sort-only likewise
        Map.of("a", new Decision(false, false, null, "no search"))); // SEARCH difference must not alter VIEW mapping
    var snapshot = capture(dataset, request);
    clearInvocations(policies);
    var row = new LinkedHashMap<String, Object>();
    row.put("pc", "C1");
    row.put("pa", "A1");
    row.put("pb", "B1");
    var mapped = mapper.map(plan, request, source(List.of(row)), snapshot);
    assertThat(mapped.rows()).singleElement().satisfies(mappedRow ->
        assertThat(mappedRow).containsExactly(entry("c", "[REDACTED]"), entry("a", "A1")));
    assertThat(mapped.fields()).extracting(Field::name).containsExactly("c", "a");
    assertThat(mapped.fields().get(0)).isSameAs(dataset.fields().get(0)); // real metadata instance, never rebuilt
    verify(policies, never()).decide(anyString(), anyString(), any());
  }

  @Test
  void maskedNullStaysNullWithoutMaskingAndScalarsKeepTypePrecisionAndNull() {
    var dataset = dataset(new Field("id", ValueType.INTEGER, true), new Field("amount", ValueType.DECIMAL, true),
        new Field("secret", ValueType.STRING, true), new Field("note", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("id", "p_id"), new FieldMapping("amount", "p_amount"),
        new FieldMapping("secret", "p_secret"), new FieldMapping("note", "p_note")));
    var request = request(List.of("id", "amount", "secret", "note"));
    stubViews(Map.of("secret", new Decision(true, true, "FULL", "PII")));
    var snapshot = capture(dataset, request);
    var big = new BigDecimal("12345678901234567890.123456789");
    var row = new LinkedHashMap<String, Object>();
    row.put("p_id", Long.MAX_VALUE);
    row.put("p_amount", big);
    row.put("p_secret", null);
    row.put("p_note", null);
    var mapped = mapper.map(plan, request, source(List.of(row)), snapshot);
    assertThat(mapped.rows()).singleElement().satisfies(mappedRow -> {
      assertThat(mappedRow).containsExactly(entry("id", Long.MAX_VALUE), entry("amount", big),
          entry("secret", null), entry("note", null));
      assertThat(mappedRow.get("amount")).isSameAs(big);
    });
    verify(policies, never()).mask(any(), any()); // masked null is neither masked nor stringified
    assertThat(row).containsExactly(entry("p_id", Long.MAX_VALUE), entry("p_amount", big),
        entry("p_secret", null), entry("p_note", null)); // source row untouched
  }

  @Test
  void resultContainersAreFreshPerCallAndIndependentFromTheSourceRows() {
    var dataset = dataset(new Field("name", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("name", "p_name")));
    var request = request(List.of("name"));
    stubViews(Map.of());
    var snapshot = capture(dataset, request);
    var sourceRow = new LinkedHashMap<String, Object>();
    sourceRow.put("p_name", "ann");
    List<Map<String, Object>> sourceRows = new ArrayList<>(List.of(sourceRow));
    var source = new ReadResult(List.of(), sourceRows, false, "COMPLETE", 0);
    var first = mapper.map(plan, request, source, snapshot);
    var second = mapper.map(plan, request, source, snapshot);
    assertThat(first).isNotSameAs(second);
    assertThat(first.rows()).isNotSameAs(second.rows()).isNotSameAs(sourceRows);
    assertThat(first.rows().get(0)).isNotSameAs(second.rows().get(0)).isNotSameAs(sourceRow);
    assertThat(first.fields()).isNotSameAs(second.fields());
    first.rows().get(0).put("name", "mutated");
    assertThat(second.rows().get(0)).containsEntry("name", "ann");
    sourceRow.put("p_name", "changed");
    sourceRow.put("p_extra", "x");
    assertThat(first.rows().get(0)).containsExactly(entry("name", "mutated"));
    assertThat(second.rows().get(0)).containsExactly(entry("name", "ann"));
  }

  @Test
  void emptySourceRowsStillProduceSnapshotDrivenColumns() {
    var dataset = dataset(new Field("name", ValueType.STRING, true), new Field("secret", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("name", "p_name"), new FieldMapping("secret", "p_secret")));
    var request = request(List.of("name", "secret"));
    stubViews(Map.of("secret", new Decision(false, false, null, "denied")));
    var snapshot = capture(dataset, request);
    var mapped = mapper.map(plan, request, source(List.of()), snapshot);
    assertThat(mapped.rows()).isEmpty();
    assertThat(mapped.fields()).extracting(Field::name).containsExactly("name");
  }

  static Stream<Arguments> resultComponents() {
    return Stream.of(Arguments.of(false, "COMPLETE", 0L), Arguments.of(true, "PREVIEW_LIMIT", 0L),
        Arguments.of(true, "PREVIEW_LIMIT", 137L));
  }

  @ParameterizedTest
  @MethodSource("resultComponents")
  void truncatedCompletenessAndElapsedMsPassThroughUnchanged(boolean truncated, String completeness, long elapsedMs) {
    var dataset = dataset(new Field("name", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("name", "p_name")));
    var request = request(List.of("name"));
    stubViews(Map.of());
    var snapshot = capture(dataset, request);
    var source = new ReadResult(List.of(new Field("p_name", ValueType.STRING, true)),
        List.of(Map.of("p_name", "ann")), truncated, completeness, elapsedMs);
    var mapped = mapper.map(plan, request, source, snapshot);
    assertThat(mapped.truncated()).isEqualTo(truncated);
    assertThat(mapped.completeness()).isEqualTo(completeness);
    assertThat(mapped.elapsedMs()).isEqualTo(elapsedMs);
    assertThat(mapped.fields()).extracting(Field::name).containsExactly("name"); // logical metadata, not source.fields
    assertThat(mapped.rows()).singleElement().satisfies(row -> assertThat(row).containsExactly(entry("name", "ann")));
  }

  @Test
  void missingEvidenceMetadataMappingNullInputsAndAggregationFailExplicitly() {
    var dataset = dataset(new Field("a", ValueType.STRING, true), new Field("b", ValueType.STRING, true));
    var plan = plan(dataset, binding(new FieldMapping("a", "pa"), new FieldMapping("b", "pb")));
    var requestAB = request(List.of("a", "b"));
    stubViews(Map.of());
    var snapshotAOnly = capture(dataset, request(List.of("a")));
    var source = source(List.of(Map.of("pa", "A1", "pb", "B1")));
    clearInvocations(policies);
    assertThatThrownBy(() -> mapper.map(plan, requestAB, source, snapshotAOnly))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("证据");
    verify(policies, never()).decide(anyString(), anyString(), any()); // missing evidence never triggers a re-decide

    // Missing logical metadata: the snapshot carries evidence for "ghost", the dataset does not.
    var ghostSnapshot = capture(dataset, request(List.of("ghost")));
    var ghostPlan = plan(dataset(new Field("a", ValueType.STRING, true)), binding(new FieldMapping("ghost", "pg")));
    assertThatThrownBy(() -> mapper.map(ghostPlan, request(List.of("ghost")), source, ghostSnapshot))
        .isInstanceOf(IllegalArgumentException.class);

    // Missing logical→physical mapping for a requested field.
    var noMappingPlan = plan(dataset, binding(new FieldMapping("a", "pa")));
    var fullSnapshot = capture(dataset, requestAB);
    assertThatThrownBy(() -> mapper.map(noMappingPlan, requestAB, source, fullSnapshot))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> mapper.map(null, requestAB, source, fullSnapshot)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> mapper.map(plan, null, source, fullSnapshot)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> mapper.map(plan, requestAB, null, fullSnapshot)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> mapper.map(plan, requestAB, source, null)).isInstanceOf(NullPointerException.class);

    var aggregation = new Aggregation(List.of("a"), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
    var aggregateRequest = new PreviewRequest(CONTEXT, List.of("a"), List.of(), List.of(), 10, aggregation);
    assertThatThrownBy(() -> mapper.map(plan, aggregateRequest, source, fullSnapshot))
        .isInstanceOf(IllegalArgumentException.class);

    // A complete snapshot over the same shape remains a working contrast.
    assertThat(mapper.map(plan, requestAB, source, fullSnapshot).rows())
        .singleElement().satisfies(row -> assertThat(row).containsExactly(entry("a", "A1"), entry("b", "B1")));
  }
}
