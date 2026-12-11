package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * H07-CACHE-KEY-UNICODE-01 / R2: the one shared strict lossless UTF-8 gate. Parametrized
 * representatives prove that a lone surrogate in any direct string component (context keys,
 * stamp version key, request field, sort field, schema field name, IN item) fails closed
 * through the real factory; legal surrogate pairs are not over-rejected, IS_NULL/NOT_NULL
 * still never read the ignored value, and rejection messages carry no subject or filter
 * plaintext. Subject and STRING predicate counterexamples entering through real
 * QuerySafety/Jackson remain unchanged in PreviewCacheKeyReviewV01Test.
 */
class PreviewCacheKeyStrictUtf8Test {
  private static final Decision BASE = new Decision(true, false, null, null);
  private static final String HIGH = "\uD800"; // lone high surrogate
  private static final String LOW = "\uDC00";  // lone low surrogate

  /** One direct string component per representative; {@code value} replaces its content. */
  private enum Component {
    CONTEXT_REGION_KEY, CONTEXT_CHANNEL_KEY, STAMP_VERSION_KEY, REQUEST_FIELD,
    SORT_FIELD, SCHEMA_FIELD_NAME, IN_ITEM
  }

  @ParameterizedTest
  @EnumSource(Component.class)
  void unpairedSurrogateFailsClosedInEveryDirectStringComponent(Component component) {
    assertThatThrownBy(() -> keyWith(component, HIGH)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void legalSupplementaryPairsAndMultibyteContentAreNotOverRejected() {
    var valid = keyWith(Component.CONTEXT_CHANNEL_KEY, "\uD83D\uDE00中文é");
    assertThat(valid.id()).matches("[0-9a-f]{64}");
    assertThat(keyWith(Component.CONTEXT_CHANNEL_KEY, "\uD83D\uDE00中文é")).isEqualTo(valid);
    assertThat(keyWith(Component.CONTEXT_CHANNEL_KEY, "?")).isNotEqualTo(valid);
    assertThat(keyWith(Component.CONTEXT_CHANNEL_KEY, "\u00e9")).isNotEqualTo(valid);
    assertThat(keyWith(Component.IN_ITEM, "\uD83D\uDE00").id()).matches("[0-9a-f]{64}");
  }

  @Test
  void isNullAndNotNullStillIgnoreValuesWithMalformedCharacters() {
    var nullValue = keyWithIgnoredValue(Operator.IS_NULL, null);
    assertThat(keyWithIgnoredValue(Operator.IS_NULL, HIGH)).isEqualTo(nullValue);
    assertThat(keyWithIgnoredValue(Operator.IS_NULL, LOW)).isEqualTo(nullValue);
    var notNullValue = keyWithIgnoredValue(Operator.NOT_NULL, null);
    assertThat(keyWithIgnoredValue(Operator.NOT_NULL, HIGH)).isEqualTo(notNullValue);
    assertThat(nullValue).isNotEqualTo(notNullValue);
  }

  @Test
  void rejectionMessagesCarryNoSubjectOrFilterPlaintext() {
    String secretSubject = "secret-subject" + HIGH;
    assertThatThrownBy(() -> {
      DatasetView dataset = baseDataset();
      var request = new PreviewRequest(new Context(7L, "r1", "c1", 9L),
          List.of("f"), List.of(), List.of(), 10);
      PreviewCacheKey.canonical(1, secretSubject,
          new ExecutionStamp(1, 2, 3, 4, Map.of("dataset", 1L)), request, dataset, snapshot(dataset, request));
    })
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("secret-subject")
        .hasMessageNotContaining(HIGH);
    String secretValue = "secret-value" + LOW;
    assertThatThrownBy(() -> {
      DatasetView dataset = baseDataset();
      var request = new PreviewRequest(new Context(7L, "r1", "c1", 9L), List.of("f"),
          List.of(new Filter("f", Operator.EQ, secretValue)), List.of(), 10);
      PreviewCacheKey.canonical(1, "subject",
          new ExecutionStamp(1, 2, 3, 4, Map.of("dataset", 1L)), request, dataset, snapshot(dataset, request));
    })
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("secret-value")
        .hasMessageNotContaining(LOW);
  }

  private static PreviewCacheKey keyWith(Component component, String value) {
    DatasetView dataset = component == Component.SCHEMA_FIELD_NAME
        ? new DatasetView(1, 1, "d", "D", List.of(new Field(value, ValueType.STRING, null, true)), 1)
        : baseDataset();
    var stamp = new ExecutionStamp(1, 2, 3, 4,
        component == Component.STAMP_VERSION_KEY ? Map.of(value, 1L) : Map.of("dataset", 1L));
    Context context = switch (component) {
      case CONTEXT_REGION_KEY -> new Context(7L, value, "c1", 9L);
      case CONTEXT_CHANNEL_KEY -> new Context(7L, "r1", value, 9L);
      default -> new Context(7L, "r1", "c1", 9L);
    };
    List<String> fields = component == Component.REQUEST_FIELD ? List.of(value) : List.of("f");
    List<Filter> filters = component == Component.IN_ITEM
        ? List.of(new Filter("f", Operator.IN, List.of(value))) : List.of();
    List<Sort> sort = component == Component.SORT_FIELD ? List.of(new Sort(value, false)) : List.of();
    var request = new PreviewRequest(context, fields, filters, sort, 10);
    return PreviewCacheKey.canonical(1, "subject", stamp, request, dataset, snapshot(dataset, request));
  }

  private static PreviewCacheKey keyWithIgnoredValue(Operator ignoredOperator, Object value) {
    DatasetView dataset = baseDataset();
    var request = new PreviewRequest(new Context(7L, "r1", "c1", 9L), List.of("f"),
        List.of(new Filter("f", ignoredOperator, value)), List.of(), 10);
    return PreviewCacheKey.canonical(1, "subject",
        new ExecutionStamp(1, 2, 3, 4, Map.of("dataset", 1L)), request, dataset, snapshot(dataset, request));
  }

  private static DatasetView baseDataset() {
    return new DatasetView(1, 1, "d", "D", List.of(
        new Field("f", ValueType.STRING, null, true),
        new Field("day", ValueType.DATE, null, true)), 1);
  }

  private static PreviewCachePolicySnapshot snapshot(DatasetView dataset, PreviewRequest request) {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(BASE);
    return PreviewCachePolicySnapshot.capture(dataset, request, new DatasetFieldAccess(policies), policies);
  }
}
