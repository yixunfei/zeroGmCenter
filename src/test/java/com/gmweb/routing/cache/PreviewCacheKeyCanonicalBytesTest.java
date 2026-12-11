package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Independent encoding fixture for the H07-PREVIEW-CACHE-KEY canonical bytes: the expected
 * SHA-256 is built from hand-written literal bytes of the documented format — never from the
 * encoder's own output. The only external material is the policy snapshot fingerprint string
 * (its own encoding is independently covered by PreviewCachePolicySnapshotTest). Also covers
 * null/empty, multi-byte and adjacent-string boundary ambiguities.
 */
class PreviewCacheKeyCanonicalBytesTest {
  private static final Decision BASE = new Decision(true, false, null, null);
  private static final Context NULL_CONTEXT = new Context(null, null, null, null);

  private static DatasetView dataset() {
    return new DatasetView(1, 1, "players", "Players", List.of(new Field("f", ValueType.STRING, null, true)), 1);
  }

  private static PreviewRequest request() {
    return new PreviewRequest(NULL_CONTEXT, List.of("f"), List.of(), List.of(), 1);
  }

  private static ExecutionStamp stamp() {
    return new ExecutionStamp(1, 2, 3, 4, new LinkedHashMap<>(Map.of("dataset", 1L)));
  }

  private static PreviewCachePolicySnapshot snapshot(DatasetView view, PreviewRequest target) {
    FieldPolicyService policies = mock(FieldPolicyService.class);
    when(policies.decide(anyString(), anyString(), any())).thenReturn(BASE);
    return PreviewCachePolicySnapshot.capture(view, target, new DatasetFieldAccess(policies), policies);
  }

  private static PreviewCacheKey key(String subject, Context context) {
    var target = new PreviewRequest(context, List.of("f"), List.of(), List.of(), 1);
    return PreviewCacheKey.canonical(1L, subject, stamp(), target, dataset(), snapshot(dataset(), target));
  }

  @Test
  void canonicalKeyMatchesIndependentLiteralByteFixture() throws Exception {
    String fingerprint = snapshot(dataset(), request()).fingerprint();
    // Documented format version 1, hand-assembled per the class documentation:
    // format | tenant | subject | datasetId | stamp ids x4 | versions | context x4 |
    // fields | filters | sort | limit | fingerprint | schema.
    String hex = "01"
        + "03" + "0000000000000001"
        + "01" + "00000001" + "61"
        + "03" + "0000000000000001"
        + "03" + "0000000000000001"
        + "03" + "0000000000000002"
        + "03" + "0000000000000003"
        + "03" + "0000000000000004"
        + "00000001"
        + "01" + "00000007" + "64617461736574"
        + "03" + "0000000000000001"
        + "00" + "00" + "00" + "00"
        + "00000001"
        + "01" + "00000001" + "66"
        + "00000000"
        + "00000000"
        + "05" + "00000001"
        + "01" + "00000040" + HexFormat.of().formatHex(fingerprint.getBytes(StandardCharsets.UTF_8))
        + "00000001"
        + "01" + "00000001" + "66"
        + "01" + "00000006" + "535452494e47";
    String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(HexFormat.of().parseHex(hex)));
    var key = PreviewCacheKey.canonical(1L, "a", stamp(), request(), dataset(), snapshot(dataset(), request()));
    assertThat(key.id()).isEqualTo(expected).matches("[0-9a-f]{64}");
  }

  @Test
  void lengthPrefixesKeepAdjacentStringsDistinct() {
    var subjectFirst = key("ab", new Context(null, "c", null, null));
    var subjectSecond = key("a", new Context(null, "bc", null, null));
    assertThat(subjectFirst).isNotEqualTo(subjectSecond);
    var wide = new DatasetView(1, 1, "d", "D", List.of(
        new Field("a", ValueType.STRING, null, true),
        new Field("ab", ValueType.STRING, null, true)), 1);
    var fieldsFirst = new PreviewRequest(NULL_CONTEXT, List.of("a"), List.of(),
        List.of(new Sort("bc", false)), 1);
    var fieldsSecond = new PreviewRequest(NULL_CONTEXT, List.of("ab"), List.of(),
        List.of(new Sort("c", false)), 1);
    var left = PreviewCacheKey.canonical(1L, "s", stamp(), fieldsFirst, wide, snapshot(wide, fieldsFirst));
    var right = PreviewCacheKey.canonical(1L, "s", stamp(), fieldsSecond, wide, snapshot(wide, fieldsSecond));
    assertThat(left).isNotEqualTo(right);
    var filterFirst = new PreviewRequest(NULL_CONTEXT, List.of("a"),
        List.of(new Filter("a", Operator.EQ, "bc")), List.of(), 1);
    var filterSecond = new PreviewRequest(NULL_CONTEXT, List.of("ab"),
        List.of(new Filter("ab", Operator.EQ, "c")), List.of(), 1);
    var filterLeft = PreviewCacheKey.canonical(1L, "s", stamp(), filterFirst, wide, snapshot(wide, filterFirst));
    var filterRight = PreviewCacheKey.canonical(1L, "s", stamp(), filterSecond, wide, snapshot(wide, filterSecond));
    assertThat(filterLeft).isNotEqualTo(filterRight);
  }

  @Test
  void nullAndEmptyContextKeysRemainDistinct() {
    var nullKey = key("s", NULL_CONTEXT);
    var emptyKey = key("s", new Context(null, "", null, null));
    assertThat(nullKey).isNotEqualTo(emptyKey);
    assertThat(nullKey.id()).isNotEqualTo(emptyKey.id());
  }

  @Test
  void multiByteSubjectsAndValuesAreStableAndDistinct() {
    var chinese = key("中文", NULL_CONTEXT);
    assertThat(chinese.id()).matches("[0-9a-f]{64}");
    assertThat(key("中文", NULL_CONTEXT)).isEqualTo(chinese);
    assertThat(key("中文a", NULL_CONTEXT)).isNotEqualTo(chinese);
    var wide = new DatasetView(1, 1, "d", "D", List.of(new Field("f", ValueType.STRING, null, true)), 1);
    var shortValue = new PreviewRequest(NULL_CONTEXT, List.of("f"),
        List.of(new Filter("f", Operator.EQ, "中")), List.of(), 1);
    var longValue = new PreviewRequest(NULL_CONTEXT, List.of("f"),
        List.of(new Filter("f", Operator.EQ, "中文")), List.of(), 1);
    var shortKey = PreviewCacheKey.canonical(1L, "s", stamp(), shortValue, wide, snapshot(wide, shortValue));
    var longKey = PreviewCacheKey.canonical(1L, "s", stamp(), longValue, wide, snapshot(wide, longValue));
    assertThat(shortKey).isNotEqualTo(longKey);
  }
}
