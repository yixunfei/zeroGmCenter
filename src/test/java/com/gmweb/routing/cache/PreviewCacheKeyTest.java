package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Decision;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Behavioral coverage of the H07-PREVIEW-CACHE-KEY canonical factory: identity/stamp/context/
 * shape/schema splitting, duplicate-preserving filter multisets, real QuerySafety normalization,
 * rejection boundaries, snapshot fingerprint key material, mutation isolation and redacted
 * printing. Independent literal-byte fixture coverage lives in PreviewCacheKeyCanonicalBytesTest.
 */
class PreviewCacheKeyTest {
  private static final Decision BASE = new Decision(true, false, null, null);
  private static final Context CONTEXT = new Context(7L, "r1", "c1", 9L);
  private static final long TENANT = 1000L;
  private static final String SUBJECT = "user-a";

  private static DatasetView dataset() {
    return new DatasetView(42, 1, "players", "Players", List.of(
        new Field("name", ValueType.STRING, null, true),
        new Field("level", ValueType.INTEGER, null, false),
        new Field("balance", ValueType.DECIMAL, null, true),
        new Field("active", ValueType.BOOLEAN, null, false),
        new Field("created", ValueType.DATE, null, true),
        new Field("updated", ValueType.DATETIME, null, true)), 3);
  }

  private static DatasetView datasetWithFields(List<Field> fields) {
    return new DatasetView(42, 1, "players", "Players", fields, 3);
  }

  private static DatasetView datasetWithId(long id) {
    return new DatasetView(id, 1, "players", "Players", dataset().fields(), 3);
  }

  private static PreviewRequest request() {
    return new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 10);
  }

  private static PreviewRequest request(Context context, List<String> fields,
      List<Filter> filters, List<Sort> sort, int limit) {
    return new PreviewRequest(context, fields, filters, sort, limit);
  }

  private static LinkedHashMap<String, Long> versions() {
    return new LinkedHashMap<>(Map.of("dataset", 1L, "route", 2L, "binding", 3L, "connection", 4L));
  }

  private static ExecutionStamp stamp() {
    return new ExecutionStamp(42, 5, 6, 7, versions());
  }

  private PreviewCachePolicySnapshot snapshot() {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(BASE);
    return PreviewCachePolicySnapshot.capture(dataset(), request(), new DatasetFieldAccess(policies), policies);
  }

  private PreviewCachePolicySnapshot snapshotFor(PreviewRequest target) {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(BASE);
    return PreviewCachePolicySnapshot.capture(dataset(), target, new DatasetFieldAccess(policies), policies);
  }

  private PreviewCachePolicySnapshot snapshotWith(Decision decision) {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(decision);
    return PreviewCachePolicySnapshot.capture(dataset(), request(), new DatasetFieldAccess(policies), policies);
  }

  private PreviewCacheKey key(ExecutionStamp stamp, PreviewRequest target,
      DatasetView view, PreviewCachePolicySnapshot snapshot) {
    return PreviewCacheKey.canonical(TENANT, SUBJECT, stamp, target, view, snapshot);
  }

  private PreviewCacheKey base() {
    return key(stamp(), request(), dataset(), snapshot());
  }

  private PreviewCacheKey baseWith(List<String> fields, List<Filter> filters, List<Sort> sort, int limit) {
    return key(stamp(), request(CONTEXT, fields, filters, sort, limit), dataset(), snapshot());
  }

  @Test
  void groupedConditionsChangeTheKeyAndCaptureSearchPolicyForTheirLeaves() {
    var low = new Filter("level", Operator.LT, 10);
    var high = new Filter("level", Operator.GT, 20);
    var and = new ConditionGroup(ConditionGroup.Logic.AND, List.of(low, high), List.of());
    var or = new ConditionGroup(ConditionGroup.Logic.OR, List.of(low, high), List.of());
    var reordered = new ConditionGroup(ConditionGroup.Logic.OR, List.of(high, low), List.of());
    var andRequest = new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 10, null, and);
    var orRequest = new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 10, null, or);
    var reorderedRequest = new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 10, null, reordered);
    var policy = snapshotFor(orRequest);
    assertThat(policy.byField()).containsKeys("name", "level");
    var orKey = key(stamp(), orRequest, dataset(), policy);
    assertThat(orKey).isNotEqualTo(key(stamp(), andRequest, dataset(), policy)).isNotEqualTo(base());
    assertThat(orKey).isEqualTo(key(stamp(), reorderedRequest, dataset(), policy));
  }

  @Test
  void identityChangesSplitKeys() {
    var otherTenant = PreviewCacheKey.canonical(TENANT + 1, SUBJECT, stamp(), request(), dataset(), snapshot());
    var otherSubject = PreviewCacheKey.canonical(TENANT, "user-b", stamp(), request(), dataset(), snapshot());
    assertThat(otherTenant).isNotEqualTo(base()).isNotEqualTo(otherSubject);
    assertThat(otherSubject).isNotEqualTo(base());
    assertThat(otherTenant.id()).isNotEqualTo(base().id());
    assertThat(otherSubject.id()).isNotEqualTo(base().id());
  }

  @Test
  void stampIdentifierChangesSplitKeys() {
    List<ExecutionStamp> variants = List.of(
        new ExecutionStamp(42, 50, 6, 7, versions()),
        new ExecutionStamp(42, 5, 60, 7, versions()),
        new ExecutionStamp(42, 5, 6, 70, versions()));
    var original = base();
    for (ExecutionStamp variant : variants) {
      assertThat(key(variant, request(), dataset(), snapshot())).isNotEqualTo(original);
    }
  }

  @Test
  void datasetIdMismatchIsRejectedAndConsistentChangeSplits() {
    assertThatThrownBy(() -> key(new ExecutionStamp(43, 5, 6, 7, versions()), request(), dataset(), snapshot()))
        .isInstanceOf(IllegalArgumentException.class);
    var counterpart = key(new ExecutionStamp(43, 5, 6, 7, versions()), request(), datasetWithId(43), snapshot());
    assertThat(counterpart).isNotEqualTo(base());
    assertThat(counterpart.id()).isNotEqualTo(base().id());
  }

  @Test
  void versionValueAndMembershipChangesSplitWhileReversedOrderSharesKey() {
    var original = base();
    var changed = new LinkedHashMap<>(versions());
    changed.put("dataset", 2L);
    assertThat(key(new ExecutionStamp(42, 5, 6, 7, changed), request(), dataset(), snapshot()))
        .isNotEqualTo(original);
    var extended = new LinkedHashMap<>(versions());
    extended.put("extra", 9L);
    assertThat(key(new ExecutionStamp(42, 5, 6, 7, extended), request(), dataset(), snapshot()))
        .isNotEqualTo(original);
    var reduced = new LinkedHashMap<>(versions());
    reduced.remove("route");
    assertThat(key(new ExecutionStamp(42, 5, 6, 7, reduced), request(), dataset(), snapshot()))
        .isNotEqualTo(original);
    var reversed = new LinkedHashMap<String, Long>();
    reversed.put("connection", 4L);
    reversed.put("binding", 3L);
    reversed.put("route", 2L);
    reversed.put("dataset", 1L);
    assertThat(key(new ExecutionStamp(42, 5, 6, 7, reversed), request(), dataset(), snapshot()))
        .isEqualTo(original);
  }

  @Test
  void contextComponentChangesSplitKeysIncludingNullVersusEmpty() {
    List<Context> variants = List.of(
        new Context(8L, "r1", "c1", 9L),
        new Context(null, "r1", "c1", 9L),
        new Context(7L, "r2", "c1", 9L),
        new Context(7L, null, "c1", 9L),
        new Context(7L, "", "c1", 9L),
        new Context(7L, "r1", null, 9L),
        new Context(7L, "r1", "c1", null));
    var original = base();
    for (Context variant : variants) {
      assertThat(key(stamp(), request(variant, List.of("name"), List.of(), List.of(), 10), dataset(), snapshot()))
          .isNotEqualTo(original);
    }
    var nullKey = key(stamp(), request(new Context(7L, null, "c1", 9L), List.of("name"), List.of(), List.of(), 10),
        dataset(), snapshot());
    var emptyKey = key(stamp(), request(new Context(7L, "", "c1", 9L), List.of("name"), List.of(), List.of(), 10),
        dataset(), snapshot());
    assertThat(nullKey).isNotEqualTo(emptyKey);
  }

  @Test
  void fieldOrderSortDirectionAndLimitChangesSplitKeys() {
    var original = base();
    assertThat(baseWith(List.of("level"), List.of(), List.of(), 10)).isNotEqualTo(original);
    var ab = baseWith(List.of("name", "level"), List.of(), List.of(), 10);
    var ba = baseWith(List.of("level", "name"), List.of(), List.of(), 10);
    assertThat(ba).isNotEqualTo(ab);
    var sortAsc = baseWith(List.of("name"), List.of(), List.of(new Sort("name", false)), 10);
    assertThat(sortAsc).isNotEqualTo(original);
    var sortDesc = baseWith(List.of("name"), List.of(), List.of(new Sort("name", true)), 10);
    assertThat(sortDesc).isNotEqualTo(sortAsc);
    var twoSorts = baseWith(List.of("name"), List.of(), List.of(new Sort("name", false), new Sort("level", true)), 10);
    var sortsReordered = baseWith(List.of("name"), List.of(), List.of(new Sort("level", true), new Sort("name", false)), 10);
    assertThat(sortsReordered).isNotEqualTo(twoSorts);
    assertThat(baseWith(List.of("name"), List.of(), List.of(), 11)).isNotEqualTo(original);
  }

  @Test
  void schemaIsTheCompleteOrderedFieldListAndChangesSplitKeys() {
    var original = base();
    var reversed = datasetWithFields(List.of(
        new Field("updated", ValueType.DATETIME, null, true),
        new Field("created", ValueType.DATE, null, true),
        new Field("active", ValueType.BOOLEAN, null, false),
        new Field("balance", ValueType.DECIMAL, null, true),
        new Field("level", ValueType.INTEGER, null, false),
        new Field("name", ValueType.STRING, null, true)));
    assertThat(key(stamp(), request(), reversed, snapshot())).isNotEqualTo(original);
    var typeChanged = datasetWithFields(List.of(
        new Field("name", ValueType.INTEGER, null, true),
        new Field("level", ValueType.INTEGER, null, false),
        new Field("balance", ValueType.DECIMAL, null, true),
        new Field("active", ValueType.BOOLEAN, null, false),
        new Field("created", ValueType.DATE, null, true),
        new Field("updated", ValueType.DATETIME, null, true)));
    assertThat(key(stamp(), request(), typeChanged, snapshot())).isNotEqualTo(original);
    var fields = new ArrayList<>(dataset().fields());
    fields.add(new Field("ghost", ValueType.STRING, null, true));
    assertThat(key(stamp(), request(), datasetWithFields(fields), snapshot())).isNotEqualTo(original);
  }

  @Test
  void filtersAreDuplicatePreservingMultisetsIgnoringInputOrder() {
    Filter level = new Filter("level", Operator.EQ, 1);
    Filter name = new Filter("name", Operator.EQ, "x");
    var single = baseWith(List.of("name"), List.of(level), List.of(), 10);
    var twice = baseWith(List.of("name"), List.of(level, level), List.of(), 10);
    assertThat(twice).isNotEqualTo(single);
    assertThat(twice.id()).isNotEqualTo(single.id());
    var first = baseWith(List.of("name"), List.of(level, name), List.of(), 10);
    var second = baseWith(List.of("name"), List.of(name, level), List.of(), 10);
    assertThat(second).isEqualTo(first);
    assertThat(second.id()).isEqualTo(first.id());
  }

  @Test
  void inListsKeepOrderAndDuplicatesAndRejectIllegalShapes() {
    var ordered = baseWith(List.of("name"), List.of(new Filter("level", Operator.IN, List.of(1, 2))), List.of(), 10);
    var swapped = baseWith(List.of("name"), List.of(new Filter("level", Operator.IN, List.of(2, 1))), List.of(), 10);
    assertThat(swapped).isNotEqualTo(ordered);
    var duplicate = baseWith(List.of("name"), List.of(new Filter("level", Operator.IN, List.of(1, 1))), List.of(), 10);
    var once = baseWith(List.of("name"), List.of(new Filter("level", Operator.IN, List.of(1))), List.of(), 10);
    assertThat(duplicate).isNotEqualTo(once);
    List<Object> tooMany = new ArrayList<>();
    for (int i = 0; i <= 100; i++) tooMany.add(i);
    List<Filter> illegal = List.of(
        new Filter("level", Operator.IN, "1,2"),
        new Filter("level", Operator.IN, List.of()),
        new Filter("level", Operator.IN, tooMany),
        new Filter("level", Operator.IN, Arrays.asList(1, null)));
    for (Filter filter : illegal) {
      assertThatThrownBy(() -> baseWith(List.of("name"), List.of(filter), List.of(), 10))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void isNullIgnoresAnyValueWithoutStringifyingAndSeparatesSiblingOperators() {
    Object poison = new Object() {
      @Override public String toString() { throw new AssertionError("IS_NULL sentinel stringified"); }
    };
    var nullValue = baseWith(List.of("name"), List.of(new Filter("name", Operator.IS_NULL, null)), List.of(), 10);
    var poisonValue = baseWith(List.of("name"), List.of(new Filter("name", Operator.IS_NULL, poison)), List.of(), 10);
    assertThat(poisonValue).isEqualTo(nullValue);
    assertThat(poisonValue.id()).isEqualTo(nullValue.id());
    var notNull = baseWith(List.of("name"), List.of(new Filter("name", Operator.NOT_NULL, null)), List.of(), 10);
    var emptyString = baseWith(List.of("name"), List.of(new Filter("name", Operator.EQ, "")), List.of(), 10);
    assertThat(notNull).isNotEqualTo(nullValue);
    assertThat(emptyString).isNotEqualTo(nullValue);
    assertThat(emptyString).isNotEqualTo(notNull);
  }

  @Test
  void querySafetyNormalizesEquivalentRawValuesToTheSameKey() {
    var fromLong = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, 1)), List.of(), 10);
    var fromString = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, "1")), List.of(), 10);
    var fromDouble = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, 1.0d)), List.of(), 10);
    assertThat(fromString).isEqualTo(fromLong);
    assertThat(fromDouble).isEqualTo(fromLong);
    var maxLong = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, Long.MAX_VALUE)), List.of(), 10);
    var maxText = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, "9223372036854775807")), List.of(), 10);
    var almostMax = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, Long.MAX_VALUE - 1)), List.of(), 10);
    assertThat(maxText).isEqualTo(maxLong);
    assertThat(almostMax).isNotEqualTo(maxLong);
    var trueBoolean = baseWith(List.of("name"), List.of(new Filter("active", Operator.EQ, Boolean.TRUE)), List.of(), 10);
    var trueText = baseWith(List.of("name"), List.of(new Filter("active", Operator.EQ, "TRUE")), List.of(), 10);
    assertThat(trueText).isEqualTo(trueBoolean);
    var instant = baseWith(List.of("name"), List.of(new Filter("updated", Operator.EQ, "2024-01-01T00:00:00Z")), List.of(), 10);
    var millis = baseWith(List.of("name"), List.of(new Filter("updated", Operator.EQ, "2024-01-01T00:00:00.000Z")), List.of(), 10);
    var nextSecond = baseWith(List.of("name"), List.of(new Filter("updated", Operator.EQ, "2024-01-01T00:00:01Z")), List.of(), 10);
    assertThat(millis).isEqualTo(instant);
    assertThat(nextSecond).isNotEqualTo(instant);
  }

  @Test
  void decimalScaleIsPreservedAndValueTypesNeverMixKeys() {
    var twoScale = baseWith(List.of("name"), List.of(new Filter("balance", Operator.EQ, "1.50")), List.of(), 10);
    var oneScale = baseWith(List.of("name"), List.of(new Filter("balance", Operator.EQ, "1.5")), List.of(), 10);
    assertThat(oneScale).isNotEqualTo(twoScale);
    var objectSame = baseWith(List.of("name"), List.of(new Filter("balance", Operator.EQ, new BigDecimal("1.50"))), List.of(), 10);
    assertThat(objectSame).isEqualTo(twoScale);
    var integerOne = baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, "1")), List.of(), 10);
    var stringOne = baseWith(List.of("name"), List.of(new Filter("name", Operator.EQ, "1")), List.of(), 10);
    var decimalOne = baseWith(List.of("name"), List.of(new Filter("balance", Operator.EQ, "1")), List.of(), 10);
    assertThat(stringOne).isNotEqualTo(integerOne);
    assertThat(decimalOne).isNotEqualTo(integerOne);
    assertThat(decimalOne).isNotEqualTo(stringOne);
  }

  @Test
  void conversionFailuresAndUnknownFieldsPropagateWithoutDefaultKey() {
    assertThatThrownBy(() -> baseWith(List.of("name"), List.of(new Filter("level", Operator.EQ, "abc")), List.of(), 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> baseWith(List.of("name"), List.of(new Filter("name", Operator.EQ, List.of("a"))), List.of(), 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> baseWith(List.of("name"), List.of(new Filter("ghost", Operator.EQ, "x")), List.of(), 10))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void missingRequiredInputsAreRejected() {
    assertThatThrownBy(() -> PreviewCacheKey.canonical(TENANT, null, stamp(), request(), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> PreviewCacheKey.canonical(TENANT, SUBJECT, null, request(), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> PreviewCacheKey.canonical(TENANT, SUBJECT, stamp(), null, dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> PreviewCacheKey.canonical(TENANT, SUBJECT, stamp(), request(), null, snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> PreviewCacheKey.canonical(TENANT, SUBJECT, stamp(), request(), dataset(), null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(null, List.of("name"), List.of(), List.of(), 10), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    var aggregate = new Aggregation(List.of(), List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
    assertThatThrownBy(() -> key(stamp(),
        new PreviewRequest(CONTEXT, List.of("name"), List.of(), List.of(), 1, aggregate), dataset(), snapshot()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void malformedStampVersionsAndDatasetMetadataAreRejected() {
    assertThatThrownBy(() -> key(new ExecutionStamp(42, 5, 6, 7, null), request(), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    var nullKey = new LinkedHashMap<String, Long>();
    nullKey.put(null, 1L);
    assertThatThrownBy(() -> key(new ExecutionStamp(42, 5, 6, 7, nullKey), request(), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    var nullValue = new LinkedHashMap<String, Long>();
    nullValue.put("dataset", null);
    assertThatThrownBy(() -> key(new ExecutionStamp(42, 5, 6, 7, nullValue), request(), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(), new DatasetView(42, 1, "k", "n", null, 3), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(), datasetWithFields(Arrays.asList((Field) null)), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(),
        datasetWithFields(List.of(new Field(null, ValueType.STRING, null, true))), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(),
        datasetWithFields(List.of(new Field("x", null, null, true))), snapshot()))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void malformedRequestListsAreRejected() {
    assertThatThrownBy(() -> key(stamp(), request(CONTEXT, null, List.of(), List.of(), 10), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(CONTEXT, Arrays.asList("name", null), List.of(), List.of(), 10),
        dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(CONTEXT, List.of("name"), null, List.of(), 10), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(CONTEXT, List.of("name"), Arrays.asList((Filter) null), List.of(), 10),
        dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(),
        request(CONTEXT, List.of("name"), List.of(new Filter(null, Operator.EQ, 1)), List.of(), 10),
        dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(),
        request(CONTEXT, List.of("name"), List.of(new Filter("name", null, "x")), List.of(), 10),
        dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(CONTEXT, List.of("name"), List.of(), null, 10), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(), request(CONTEXT, List.of("name"), List.of(), Arrays.asList((Sort) null), 10),
        dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> key(stamp(),
        request(CONTEXT, List.of("name"), List.of(), List.of(new Sort(null, false)), 10), dataset(), snapshot()))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void captureOrderDoesNotChangeTheKey() {
    var ordered = snapshotFor(request(CONTEXT, List.of("name", "level"), List.of(), List.of(), 10));
    var reordered = snapshotFor(request(CONTEXT, List.of("level", "name"), List.of(), List.of(), 10));
    assertThat(ordered.fingerprint()).isEqualTo(reordered.fingerprint());
    var request = request(CONTEXT, List.of("name", "level"), List.of(), List.of(), 10);
    assertThat(key(stamp(), request, dataset(), reordered)).isEqualTo(key(stamp(), request, dataset(), ordered));
  }

  static List<Decision> decisionVariants() {
    return List.of(
        new Decision(false, false, null, null),
        new Decision(true, true, null, null),
        new Decision(true, false, "MASK", null),
        new Decision(true, false, null, "REASON"));
  }

  @ParameterizedTest
  @MethodSource("decisionVariants")
  void anySnapshotDecisionComponentChangeSplitsKeys(Decision changed) {
    var original = base();
    var variant = key(stamp(), request(), dataset(), snapshotWith(changed));
    assertThat(variant).isNotEqualTo(original);
    assertThat(variant.id()).isNotEqualTo(original.id());
    var repeat = key(stamp(), request(), dataset(), snapshotWith(changed));
    assertThat(variant).isEqualTo(repeat);
  }

  @Test
  void keyConstructionNeverTouchesThePolicyService() {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(BASE);
    var snapshot = PreviewCachePolicySnapshot.capture(dataset(), request(), new DatasetFieldAccess(policies), policies);
    clearInvocations(policies);
    key(stamp(), request(), dataset(), snapshot);
    verifyNoInteractions(policies);
  }

  @Test
  void inputMutationsAfterConstructionKeepIdEqualsAndHashCode() {
    var fields = new ArrayList<>(List.of("name"));
    var inList = new ArrayList<Object>(List.of(1, 2));
    var filters = new ArrayList<Filter>();
    filters.add(new Filter("level", Operator.IN, inList));
    var sort = new ArrayList<>(List.of(new Sort("name", false)));
    var versions = versions();
    var stamp = new ExecutionStamp(42, 5, 6, 7, versions);
    var request = request(CONTEXT, fields, filters, sort, 10);
    var snapshot = snapshotFor(request);
    var key = key(stamp, request, dataset(), snapshot);
    var fresh = key(stamp, request, dataset(), snapshotFor(request));
    String id = key.id();
    fields.clear();
    filters.clear();
    inList.clear();
    sort.clear();
    versions.clear();
    assertThat(key.id()).isEqualTo(id);
    assertThat(key).isEqualTo(fresh);
    assertThat(key.hashCode()).isEqualTo(fresh.hashCode());
    assertThat(key.toString()).isEqualTo(fresh.toString());
  }

  @Test
  void equalityHashCodeAndPrintingExposeDigestOnly() {
    var first = base();
    var second = base();
    assertThat(first).isEqualTo(second);
    assertThat(first.hashCode()).isEqualTo(second.hashCode());
    assertThat(first.id()).isEqualTo(second.id()).matches("[0-9a-f]{64}");
    var secret = baseWith(List.of("name"), List.of(new Filter("name", Operator.EQ, "SECRET_VALUE")), List.of(), 10);
    assertThat(secret.toString()).isEqualTo("PreviewCacheKey[id=" + secret.id() + "]");
    assertThat(secret.toString()).doesNotContain("SECRET_VALUE", SUBJECT, "r1");
  }
}
