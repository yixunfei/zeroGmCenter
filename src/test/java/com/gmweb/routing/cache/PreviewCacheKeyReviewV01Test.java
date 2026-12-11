package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Decision;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Independent V01 counterexamples; invokes the real factory, never a mirror encoder. */
class PreviewCacheKeyReviewV01Test {
  private static final DatasetView DATASET = new DatasetView(1, 1, "d", "D",
      List.of(new Field("f", ValueType.STRING, null, true),
          new Field("day", ValueType.DATE, null, true)), 1);
  private static final ExecutionStamp STAMP = new ExecutionStamp(1, 2, 3, 4, Map.of("dataset", 1L));

  private static PreviewRequest request(String field, String value) {
    var request = new PreviewRequest(new Context(null, null, null, null), List.of("f"),
        List.of(new Filter(field, Operator.EQ, value)), List.of(), 1);
    QuerySafety.validate(new ReadRequest("", "d", request.fields(), request.filters(),
        request.sort(), request.limit()), DATASET.fields());
    return request;
  }

  private static PreviewCacheKey key(String subject, PreviewRequest request) {
    var policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(new Decision(true, false, null, null));
    var snapshot = PreviewCachePolicySnapshot.capture(DATASET, request, new DatasetFieldAccess(policies), policies);
    return PreviewCacheKey.canonical(1, subject, STAMP, request, DATASET, snapshot);
  }

  private static String decodedSurrogate(String hex) throws Exception {
    return new ObjectMapper().readValue("\"\\u" + hex + "\"", String.class);
  }

  private static void assertSeparatedOrRejected(PreviewCacheKey ordinary, Supplier<PreviewCacheKey> candidate) {
    PreviewCacheKey malformed;
    try {
      malformed = candidate.get();
    } catch (IllegalArgumentException rejected) {
      return; // A strict UTF-8 encoder may fail closed instead of accepting malformed UTF-16.
    }
    assertThat(malformed).as("distinct input must not alias literal question mark before hashing")
        .isNotEqualTo(ordinary);
  }

  @ParameterizedTest
  @ValueSource(strings = {"D800", "DC00"})
  void malformedSubjectCannotAliasQuestionMark(String hex) throws Exception {
    String malformed = decodedSurrogate(hex);
    assertThat(malformed).isNotEqualTo("?");
    var request = request("f", "ordinary");
    assertSeparatedOrRejected(key("?", request), () -> key(malformed, request));
  }

  @ParameterizedTest
  @ValueSource(strings = {"D800", "DC00"})
  void validatedStringPredicateCannotAliasQuestionMark(String hex) throws Exception {
    String malformed = decodedSurrogate(hex);
    var malformedRequest = request("f", malformed); // Real QuerySafety.validate accepts it.
    assertThat(QuerySafety.value(DATASET.fields().get(0), malformed)).isEqualTo(malformed).isNotEqualTo("?");
    assertSeparatedOrRejected(key("s", request("f", "?")), () -> key("s", malformedRequest));
  }

  @Test
  void validUnicodeIncludingSupplementaryPairRemainsAcceptedAndDistinct() {
    var unicode = key("\u4e2d\u6587\uD83D\uDE00", request("f", "\u00e9\uD83D\uDE00"));
    assertThat(key("\u4e2d\u6587\uD83D\uDE00", request("f", "\u00e9\uD83D\uDE00"))).isEqualTo(unicode);
    assertThat(key("?", request("f", "\u00e9\uD83D\uDE00"))).isNotEqualTo(unicode);
    assertThat(key("\u4e2d\u6587\uD83D\uDE00", request("f", "?"))).isNotEqualTo(unicode);
  }

  @Test
  void dateUsesRealNormalizationAndDistinctDaysStaySeparate() {
    assertThat(QuerySafety.value(DATASET.fields().get(1), "2026-10-09")).isEqualTo("2026-10-09");
    assertThat(key("s", request("day", "2026-10-09"))).isEqualTo(key("s", request("day", "2026-10-09")))
        .isNotEqualTo(key("s", request("day", "2026-10-10")));
  }
}
