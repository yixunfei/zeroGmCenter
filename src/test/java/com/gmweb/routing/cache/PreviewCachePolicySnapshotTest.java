package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot.FieldDecisionPair;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class PreviewCachePolicySnapshotTest {
  private static final Context CONTEXT = new Context(1L, null, null, null);
  private static final Decision BASE = new Decision(true, false, null, null);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final DatasetFieldAccess access = new DatasetFieldAccess(policies);

  private static DatasetView dataset() {
    return new DatasetView(42, 1, "players", "Players",
        List.of(new Field("unrelated", ValueType.STRING, null, true)), 1);
  }

  private static PreviewRequest request(List<String> fields) {
    return new PreviewRequest(CONTEXT, fields, List.of(), List.of(), 10);
  }

  private PreviewCachePolicySnapshot capture(PreviewRequest request) {
    return PreviewCachePolicySnapshot.capture(dataset(), request, access, policies);
  }

  private PreviewCachePolicySnapshot snapshot(List<String> fields, Decision view, Decision search) {
    when(policies.decide(anyString(), anyString(), any())).thenAnswer(call ->
        call.getArgument(2) == Action.VIEW ? view : search);
    return capture(request(fields));
  }

  @Test
  void capturesExactOrderedUnionAndBothCompleteDecisionsWithoutReadingFilterValues() {
    Decision view = new Decision(false, true, "MASK_SENTINEL", "REASON_SENTINEL");
    Decision search = new Decision(true, false, null, null);
    when(policies.decide(anyString(), anyString(), any())).thenAnswer(call ->
        call.getArgument(2) == Action.VIEW ? view : search);
    Filter guarded = mock(Filter.class);
    when(guarded.field()).thenReturn("filterOnly");
    Object poison = new Object() {
      @Override public String toString() { throw new AssertionError("filter value stringified"); }
    };
    var fields = new ArrayList<>(List.of("b", "a", "b"));
    var filters = new ArrayList<>(List.of(new Filter("a", Operator.EQ, poison), guarded, guarded));
    var sort = new ArrayList<>(List.of(new Sort("filterOnly", false), new Sort("sortOnly", true)));
    var captured = capture(new PreviewRequest(CONTEXT, fields, filters, sort, 10));

    assertThat(captured.byField().keySet()).containsExactly("b", "a", "filterOnly", "sortOnly");
    for (String field : List.of("b", "a", "filterOnly", "sortOnly")) {
      assertThat(captured.byField().get(field)).isEqualTo(new FieldDecisionPair(view, search));
      assertThat(captured.byField().get(field).view()).isSameAs(view);
      assertThat(captured.byField().get(field).search()).isSameAs(search);
    }
    var order = inOrder(policies);
    for (String field : List.of("b", "a", "filterOnly", "sortOnly")) {
      order.verify(policies).decide("dataset:42", field, Action.VIEW);
      order.verify(policies).decide("dataset:42", field, Action.SEARCH);
    }
    verifyNoMoreInteractions(policies); // also excludes EDIT/EXPORT and unrelated dataset fields
    verify(guarded, times(2)).field();
    verifyNoMoreInteractions(guarded); // value() was never read
    String fingerprint = captured.fingerprint();
    fields.clear(); filters.clear(); sort.clear();
    assertThat(captured.byField().keySet()).containsExactly("b", "a", "filterOnly", "sortOnly");
    assertThat(captured.fingerprint()).isEqualTo(fingerprint);
    assertThatThrownBy(() -> captured.byField().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> captured.byField().put("new", new FieldDecisionPair(BASE, BASE)))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> captured.byField().entrySet().iterator().next()
        .setValue(new FieldDecisionPair(BASE, BASE))).isInstanceOf(UnsupportedOperationException.class);
  }

  static Stream<Arguments> componentChanges() {
    List<Decision> variants = List.of(new Decision(false, false, null, null),
        new Decision(true, true, null, null), new Decision(true, false, "", null),
        new Decision(true, false, null, ""));
    return Stream.of(Action.VIEW, Action.SEARCH).flatMap(action ->
        variants.stream().map(decision -> Arguments.of(action, decision)));
  }

  @ParameterizedTest
  @MethodSource("componentChanges")
  void comparesEveryComponentOnEachSide(Action side, Decision changed) {
    var original = snapshot(List.of("a"), BASE, BASE);
    var different = snapshot(List.of("a"), side == Action.VIEW ? changed : BASE,
        side == Action.SEARCH ? changed : BASE);
    assertThat(original.sameAs(different)).isFalse();
    assertThat(different.sameAs(original)).isFalse();
    assertThat(original.fingerprint()).isNotEqualTo(different.fingerprint());
    var equal = snapshot(List.of("a"), new Decision(true, false, null, null),
        new Decision(true, false, null, null));
    assertThat(original.sameAs(equal)).isTrue();
    assertThat(original.fingerprint()).isEqualTo(equal.fingerprint());
  }

  @Test
  void comparesFieldSetIgnoringCaptureOrderButDetectingAdditionsAndRemovals() {
    var original = snapshot(List.of("b", "a"), BASE, BASE);
    var reordered = snapshot(List.of("a", "b"), BASE, BASE);
    assertThat(original.byField().keySet()).containsExactly("b", "a");
    assertThat(reordered.byField().keySet()).containsExactly("a", "b");
    assertThat(original.sameAs(reordered)).isTrue();
    assertThat(reordered.sameAs(original)).isTrue();
    assertThat(original.fingerprint()).isEqualTo(reordered.fingerprint());
    assertThat(original.sameAs(snapshot(List.of("a"), BASE, BASE))).isFalse();
    assertThat(original.sameAs(snapshot(List.of("a", "b", "c"), BASE, BASE))).isFalse();
    assertThat(original.sameAs(null)).isFalse();
  }

  @Test
  void retainsCapturedFactsUntilAnotherCaptureAndNeverQueriesFromAccessors() {
    var current = new AtomicReference<>(BASE);
    when(policies.decide(anyString(), anyString(), any())).thenAnswer(call -> current.get());
    var first = capture(request(List.of("a")));
    var equal = capture(request(List.of("a")));
    String fingerprint = first.fingerprint();
    Decision later = new Decision(false, true, "later mask", "later reason");
    current.set(later);
    clearInvocations(policies);
    assertThat(first.byField().get("a")).isEqualTo(new FieldDecisionPair(BASE, BASE));
    assertThat(first.fingerprint()).isEqualTo(fingerprint);
    assertThat(first.sameAs(equal)).isTrue();
    first.toString();
    verifyNoInteractions(policies);
    var next = capture(request(List.of("a")));
    assertThat(next.byField().get("a")).isEqualTo(new FieldDecisionPair(later, later));
    assertThat(next.sameAs(first)).isFalse();
    verify(policies).decide("dataset:42", "a", Action.VIEW);
    verify(policies).decide("dataset:42", "a", Action.SEARCH);
    verifyNoMoreInteractions(policies);
  }

  @Test
  void propagatesMidCaptureSearchFailureUnchangedWithoutPublishingRetryOrLaterCalls() {
    RuntimeException failure = new IllegalStateException("controlled failure");
    when(policies.decide(anyString(), anyString(), any())).thenAnswer(call -> {
      if (call.getArgument(1).equals("b") && call.getArgument(2) == Action.SEARCH) throw failure;
      return BASE;
    });
    var result = new AtomicReference<PreviewCachePolicySnapshot>();
    assertThatThrownBy(() -> result.set(capture(request(List.of("a", "b", "c")))))
        .isSameAs(failure);
    assertThat(result.get()).isNull();
    var order = inOrder(policies);
    order.verify(policies).decide("dataset:42", "a", Action.VIEW);
    order.verify(policies).decide("dataset:42", "a", Action.SEARCH);
    order.verify(policies).decide("dataset:42", "b", Action.VIEW);
    order.verify(policies).decide("dataset:42", "b", Action.SEARCH);
    verifyNoMoreInteractions(policies);
    assertThat(snapshot(List.of("a", "b", "c"), BASE, BASE).byField()).hasSize(3);
  }

  @ParameterizedTest
  @EnumSource(value = Action.class, names = {"VIEW", "SEARCH"})
  void rejectsNullDecisionImmediately(Action side) {
    when(policies.decide(anyString(), anyString(), any())).thenAnswer(call ->
        call.getArgument(2) == side ? null : BASE);
    assertThatThrownBy(() -> capture(request(List.of("a", "later"))))
        .isInstanceOf(NullPointerException.class).hasMessage(side + " decision is required");
    verify(policies).decide("dataset:42", "a", Action.VIEW);
    if (side == Action.SEARCH) verify(policies).decide("dataset:42", "a", Action.SEARCH);
    verifyNoMoreInteractions(policies);
  }

  @Test
  void rejectsMissingInputsAndAggregationBeforeAnyPolicyCall() {
    PreviewRequest valid = request(List.of("a"));
    assertThatThrownBy(() -> PreviewCachePolicySnapshot.capture(null, valid, access, policies))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> capture(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> PreviewCachePolicySnapshot.capture(dataset(), valid, null, policies))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> PreviewCachePolicySnapshot.capture(dataset(), valid, access, null))
        .isInstanceOf(NullPointerException.class);
    List<PreviewRequest> malformed = List.of(
        new PreviewRequest(null, List.of("a"), List.of(), List.of(), 1),
        request(null), request(Arrays.asList("a", null)),
        new PreviewRequest(CONTEXT, List.of("a"), null, List.of(), 1),
        new PreviewRequest(CONTEXT, List.of("a"), Arrays.asList((Filter) null), List.of(), 1),
        new PreviewRequest(CONTEXT, List.of("a"), List.of(new Filter(null, Operator.EQ, null)), List.of(), 1),
        new PreviewRequest(CONTEXT, List.of("a"), List.of(), null, 1),
        new PreviewRequest(CONTEXT, List.of("a"), List.of(), Arrays.asList((Sort) null), 1),
        new PreviewRequest(CONTEXT, List.of("a"), List.of(), List.of(new Sort(null, false)), 1));
    for (PreviewRequest bad : malformed) {
      assertThatThrownBy(() -> capture(bad)).isInstanceOf(NullPointerException.class);
    }
    var aggregate = new Aggregation(List.of(), List.of(new Aggregation.Metric(
        Aggregation.Operation.COUNT_ROWS, null)));
    assertThatThrownBy(() -> capture(new PreviewRequest(CONTEXT, List.of("a"), List.of(),
        List.of(), 1, aggregate))).isInstanceOf(IllegalArgumentException.class);
    DatasetFieldAccess missingResource = mock(DatasetFieldAccess.class);
    assertThatThrownBy(() -> PreviewCachePolicySnapshot.capture(dataset(), valid, missingResource, policies))
        .isInstanceOf(NullPointerException.class).hasMessage("resource is required");
    verifyNoInteractions(policies);
  }

  @Test
  void fingerprintMatchesIndependentLiteralByteFixtureIncludingUtf8AndNullVersusEmpty() throws Exception {
    // Format 1, one field "中" (e4 b8 ad), VIEW=(true,false,null,""),
    // SEARCH=(false,true,"é",null). Literal bytes derived from the documented format, no encoder helper.
    String hex = "01" + "00000001" + "01" + "00000003" + "e4b8ad"
        + "10" + "0201" + "0200" + "00" + "0100000000"
        + "11" + "0200" + "0201" + "0100000002c3a9" + "00";
    String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(HexFormat.of().parseHex(hex)));
    var snapshot = snapshot(List.of("中"), new Decision(true, false, null, ""),
        new Decision(false, true, "é", null));
    assertThat(snapshot.fingerprint()).isEqualTo(expected).matches("[0-9a-f]{64}");
  }

  @Test
  void fingerprintSeparatesStringBoundariesFieldNamesAndActionSides() {
    var left = snapshot(List.of("a"), new Decision(true, false, "ab", "c"), BASE);
    var right = snapshot(List.of("a"), new Decision(true, false, "a", "bc"), BASE);
    assertThat(left.sameAs(right)).isFalse();
    assertThat(left.fingerprint()).isNotEqualTo(right.fingerprint());
    var swapped = snapshot(List.of("a"), BASE, new Decision(true, false, "ab", "c"));
    assertThat(left.sameAs(swapped)).isFalse();
    assertThat(left.fingerprint()).isNotEqualTo(swapped.fingerprint());
    var names1 = snapshot(List.of("ab", "c"), BASE, BASE);
    var names2 = snapshot(List.of("a", "bc"), BASE, BASE);
    assertThat(names1.sameAs(names2)).isFalse();
    assertThat(names1.fingerprint()).isNotEqualTo(names2.fingerprint());
  }

  @Test
  void implicitPrintingRedactsSnapshotAndPairEvidence() {
    var snapshot = snapshot(List.of("FIELD_SENTINEL"),
        new Decision(true, true, "MASK_SENTINEL", "REASON_SENTINEL"), BASE);
    assertThat(snapshot.toString()).isEqualTo("PreviewCachePolicySnapshot[redacted]");
    assertThat(snapshot.byField().get("FIELD_SENTINEL").toString()).isEqualTo("FieldDecisionPair[redacted]");
  }
}
