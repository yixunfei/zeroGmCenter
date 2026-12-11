package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Classification;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Limits;
import com.gmweb.routing.cache.PreviewCacheValueCodec.OutcomeKind;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Out-of-domain values (O3), structural damage and their strict separation from legal nulls. */
class PreviewCacheValueCodecDomainTest {

  private static Field column() {
    return new Field("v", ValueType.STRING, null, true);
  }

  private static ReadResult singleValueRow(Object value) {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put("v", value);
    return new ReadResult(List.of(column()), List.of(row), false, null, 0L);
  }

  /** Exact-class domain check: subclasses, unknown Numbers, arrays and mutable containers never share. */
  static Stream<Arguments> foreignValues() {
    return Stream.of(
        Arguments.of(new BigDecimal("1.25") {}), // BigDecimal subclass: not exactly java.math.BigDecimal
        Arguments.of(new AtomicInteger(7)),
        Arguments.of(new AtomicLong(9)),
        Arguments.of(new int[] {1, 2}),
        Arguments.of((Object) new Object[] {"x"}), // wrapped: keep the array itself as one argument
        Arguments.of(new ArrayList<>()),
        Arguments.of(new HashMap<>()),
        Arguments.of(new java.util.Date(0L)),
        Arguments.of(new StringBuilder("hi")));
  }

  @ParameterizedTest
  @MethodSource("foreignValues")
  void outOfDomainValuesYieldNotShareableWithoutPayload(Object foreign) {
    Classification classification = PreviewCacheValueCodec.freeze(singleValueRow(foreign));
    assertThat(classification.kind()).isEqualTo(OutcomeKind.NOT_SHAREABLE);
    assertThat(classification.storageEligible()).isFalse();
    assertThat(classification.payload()).isNull(); // no shareable view of the foreign value
  }

  private static final class ForeignValue {
    int toStringCalls;

    @Override
    public String toString() {
      toStringCalls++;
      return "FOREIGN-TO-STRING";
    }
  }

  /** The foreign object is never stringified, never retained, and the input stays untouched. */
  @Test
  void foreignValueIsNeverStringifiedRetainedOrAttachedAndInputUntouched() {
    ForeignValue foreign = new ForeignValue();
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put("v", foreign);
    List<Map<String, Object>> rows = new ArrayList<>();
    rows.add(row);
    ReadResult input = new ReadResult(new ArrayList<>(List.of(column())), rows, false, null, 0L);

    // Hand-made expectation snapshot, independent of the codec under test.
    Map<String, Object> expectedRowContent = new LinkedHashMap<>(row);

    Classification classification = PreviewCacheValueCodec.freeze(input);

    assertThat(classification.kind()).isEqualTo(OutcomeKind.NOT_SHAREABLE);
    assertThat(classification.payload()).isNull();
    assertThat(foreign.toStringCalls).isZero(); // no automatic toString during scan/copy/measure
    assertThat(classification.toString()).doesNotContain("FOREIGN-TO-STRING");
    // Input not modified: same list size, same single row, same value reference, content unchanged.
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).isSameAs(row);
    assertThat(row).containsExactlyInAnyOrderEntriesOf(expectedRowContent);
    assertThat(row.get("v")).isSameAs(foreign);
  }

  /** A limit overshoot never stops the domain scan: last-row foreign value still yields O3, not O2. */
  @Test
  void limitOvershootWithLastRowForeignValueIsStillNotShareable() {
    LinkedHashMap<String, Object> first = new LinkedHashMap<>();
    first.put("v", "ok");
    LinkedHashMap<String, Object> last = new LinkedHashMap<>();
    ForeignValue foreign = new ForeignValue();
    last.put("v", foreign);
    List<Map<String, Object>> rows = List.of(first, last);
    ReadResult input = new ReadResult(List.of(column()), rows, false, null, 0L);

    // Row limit exceeded (2 rows > 1) — yet the last row is out of domain: O3 wins over O2.
    Classification rowOvershoot = PreviewCacheValueCodec.freeze(input, new Limits(1, 1_000_000));
    assertThat(rowOvershoot.kind()).isEqualTo(OutcomeKind.NOT_SHAREABLE);
    assertThat(rowOvershoot.payload()).isNull();

    // Byte limit already exceeded on the first row — the domain scan still ran to the last row.
    Classification byteOvershoot = PreviewCacheValueCodec.freeze(input, new Limits(1, 0));
    assertThat(byteOvershoot.kind()).isEqualTo(OutcomeKind.NOT_SHAREABLE);
    assertThat(byteOvershoot.payload()).isNull();
    assertThat(foreign.toStringCalls).isZero();
  }

  /** Malformed structures raise IllegalArgumentException; they are neither O3 nor legal null cells. */
  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void malformedStructureThrowsArgumentAndStaysDistinctFromNullCells() {
    assertThatThrownBy(() -> PreviewCacheValueCodec.freeze(null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PreviewCacheValueCodec.freeze(
        new ReadResult(null, List.of(), false, null, 0L)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PreviewCacheValueCodec.freeze(
        new ReadResult(List.of(column()), null, false, null, 0L)))
        .isInstanceOf(IllegalArgumentException.class);

    List<Map<String, Object>> nullRow = new ArrayList<>();
    nullRow.add(null);
    assertThatThrownBy(() -> PreviewCacheValueCodec.freeze(
        new ReadResult(List.of(column()), nullRow, false, null, 0L)))
        .isInstanceOf(IllegalArgumentException.class);

    List<Field> nullFieldEntry = new ArrayList<>();
    nullFieldEntry.add(null);
    assertThatThrownBy(() -> PreviewCacheValueCodec.freeze(
        new ReadResult(nullFieldEntry, List.of(), false, null, 0L)))
        .isInstanceOf(IllegalArgumentException.class);

    Map rawRow = new LinkedHashMap();
    rawRow.put(Integer.valueOf(1), "x");
    List<Map<String, Object>> nonStringKey = List.of((Map<String, Object>) rawRow);
    assertThatThrownBy(() -> PreviewCacheValueCodec.freeze(
        new ReadResult(List.of(column()), nonStringKey, false, null, 0L)))
        .isInstanceOf(IllegalArgumentException.class);

    // Contrast: a legal null cell is O1, a foreign value is an O3 outcome — never an exception.
    assertThat(PreviewCacheValueCodec.freeze(singleValueRow(null)).kind())
        .isEqualTo(OutcomeKind.STOREABLE);
    assertThat(PreviewCacheValueCodec.freeze(singleValueRow(new AtomicInteger(1))).kind())
        .isEqualTo(OutcomeKind.NOT_SHAREABLE);
  }
}
