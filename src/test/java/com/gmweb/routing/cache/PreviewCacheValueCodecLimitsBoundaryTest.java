package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Classification;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Limits;
import com.gmweb.routing.cache.PreviewCacheValueCodec.OutcomeKind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Row/byte limit boundaries against the declared deterministic encoding, verified with
 * hand-computed fixture budgets and narrowing limits (never derived from codec output).
 *
 * Declared encoding for the fixtures below: ReadResult = 1B truncated + 4B field count
 * + per field [4B name length + UTF-8 name + 4B type ordinal + 1B null tag or
 * 4B length + UTF-8 nativeType + 1B nullable] + 4B row count + per row [4B entry count
 * + per entry (4B key length + UTF-8 key + 1B type tag + value payload)] + completeness
 * [1B null tag, or 1B + 4B + UTF-8] + 8B elapsedMs; STRING payload = 4B length + UTF-8.
 */
class PreviewCacheValueCodecLimitsBoundaryTest {

  private static ReadResult singleRowResult(String value) {
    return new ReadResult(
        List.of(new Field("v", ValueType.STRING, null, true)),
        List.of(new LinkedHashMap<>(Map.of("v", value))),
        false, null, 0L);
  }

  // Fixture A ("xx"): 1 + [4 + (5+4+1+1)] + 4 + [4 + 5 + (1+4+2)] + 1 + 8 = 1+15+4+16+1+8 = 45 bytes.
  // Fixture B ("xxx"): same shape with one more UTF-8 byte = 46 bytes.
  // Fixture C ("中"): one char but three real UTF-8 bytes = 46 bytes (44/45 would betray char-count accounting).

  @Test
  void byteBudgetExactlyAtLimitIsStorableAndOneOverIsShareOnly() {
    assertThat(PreviewCacheValueCodec.freeze(singleRowResult("xx"), new Limits(200, 45)).kind())
        .isEqualTo(OutcomeKind.STOREABLE); // 45 <= 45: inclusive boundary storable
    assertThat(PreviewCacheValueCodec.freeze(singleRowResult("xx"), new Limits(200, 44)).kind())
        .isEqualTo(OutcomeKind.SHARE_ONLY); // 45 > 44
    assertThat(PreviewCacheValueCodec.freeze(singleRowResult("xxx"), new Limits(200, 46)).kind())
        .isEqualTo(OutcomeKind.STOREABLE); // 46 <= 46
    assertThat(PreviewCacheValueCodec.freeze(singleRowResult("xxx"), new Limits(200, 45)).kind())
        .isEqualTo(OutcomeKind.SHARE_ONLY); // 46 > 45: over-by-one changes only storage eligibility
  }

  @Test
  void multiByteCharactersAreCountedAsRealUtf8Bytes() {
    // "中" is 1 char but 3 UTF-8 bytes; total 46. A length()-based account would claim 44.
    assertThat(PreviewCacheValueCodec.freeze(singleRowResult("中"), new Limits(200, 46)).kind())
        .isEqualTo(OutcomeKind.STOREABLE);
    assertThat(PreviewCacheValueCodec.freeze(singleRowResult("中"), new Limits(200, 45)).kind())
        .isEqualTo(OutcomeKind.SHARE_ONLY);
  }

  /** 200 rows within the default row limit are storable; the 201st row flips to share-only. */
  @Test
  void rowLimitBoundaryAtTwoHundredRows() {
    List<Map<String, Object>> twoHundred = new ArrayList<>();
    for (int i = 0; i < 200; i++) {
      LinkedHashMap<String, Object> row = new LinkedHashMap<>();
      row.put("v", "x");
      twoHundred.add(row);
    }
    ReadResult atLimit = new ReadResult(
        List.of(new Field("v", ValueType.STRING, null, true)), twoHundred, false, null, 0L);
    assertThat(PreviewCacheValueCodec.freeze(atLimit).kind()).isEqualTo(OutcomeKind.STOREABLE);

    List<Map<String, Object>> twoHundredOne = new ArrayList<>(twoHundred);
    LinkedHashMap<String, Object> extra = new LinkedHashMap<>();
    extra.put("v", "x");
    twoHundredOne.add(extra);
    ReadResult overLimit = new ReadResult(
        List.of(new Field("v", ValueType.STRING, null, true)), twoHundredOne, false, null, 0L);
    assertThat(PreviewCacheValueCodec.freeze(overLimit).kind()).isEqualTo(OutcomeKind.SHARE_ONLY);
  }

  /** O2 still provides the complete payload: nothing truncated, nothing reported as failure. */
  @Test
  void overLimitPayloadRemainsCompleteAndProjectable() {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int i = 0; i < 250; i++) {
      LinkedHashMap<String, Object> row = new LinkedHashMap<>();
      row.put("v", "row-" + i);
      rows.add(row);
    }
    ReadResult input = new ReadResult(
        List.of(new Field("v", ValueType.STRING, null, true)), rows, false, null, 9L);

    Classification classification = PreviewCacheValueCodec.freeze(input);
    assertThat(classification.kind()).isEqualTo(OutcomeKind.SHARE_ONLY);
    assertThat(classification.storageEligible()).isFalse();

    // Complete payload: every row with full content, key order intact, elapsedMs untouched.
    assertThat(classification.payload().rows()).hasSize(250);
    assertThat(classification.payload().rows().get(249).get("v")).isEqualTo("row-249");
    assertThat(classification.payload().elapsedMs()).isEqualTo(9L);

    ReadResult response = classification.payload().toResponse();
    assertThat(response.rows()).hasSize(250);
    assertThat(response.rows().get(0).get("v")).isEqualTo("row-0");
    assertThat(response.rows().get(249).get("v")).isEqualTo("row-249");
    assertThat(response.elapsedMs()).isEqualTo(9L);
    assertThat(response.rows().get(0)).containsKey("v");
  }

  /** Zero-row result with a hand-computed 29-byte budget: inclusive storable boundary for both limits. */
  @Test
  void narrowingLimitsAcceptZeroRowsAtExactByteBudget() {
    ReadResult empty = new ReadResult(
        List.of(new Field("v", ValueType.STRING, null, true)), List.of(), false, null, 0L);
    // 1 + 15 + 4 + 0 rows + 1 + 8 = 29 bytes exactly.
    Classification atBudget = PreviewCacheValueCodec.freeze(empty, new Limits(0, 29));
    assertThat(atBudget.kind()).isEqualTo(OutcomeKind.STOREABLE);
    Classification underBudget = PreviewCacheValueCodec.freeze(empty, new Limits(0, 28));
    assertThat(underBudget.kind()).isEqualTo(OutcomeKind.SHARE_ONLY);
  }

  /** Limits only narrow the production defaults; wider or negative values are rejected. */
  @Test
  void limitsOnlyNarrowProductionDefaults() {
    assertThatThrownBy(() -> new Limits(-1, 100)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Limits(201, 100)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Limits(0, -1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Limits(0, 1_000_001)).isInstanceOf(IllegalArgumentException.class);
    // Legal narrowing edges.
    assertThat(new Limits(0, 0).rowLimit()).isZero();
    assertThat(new Limits(200, 1_000_000).byteLimit()).isEqualTo(1_000_000L);
  }
}
