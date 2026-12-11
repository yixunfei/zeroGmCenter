package com.gmweb.routing.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Classification;
import com.gmweb.routing.cache.PreviewCacheValueCodec.OutcomeKind;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Payload;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Freeze fidelity, input isolation and response projection against the real production codec. */
class PreviewCacheValueCodecTest {

  private static Field column() {
    return new Field("v", ValueType.STRING, "VARCHAR(64)", false);
  }

  /** Full whitelist mixed with legal nulls; five ReadResult components and Field tuples preserved. */
  @Test
  void preservesWhitelistValuesNullsFieldTuplesAndFiveComponents() {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put("s", "文本值");
    row.put("b", Boolean.TRUE);
    row.put("i", 42);
    row.put("l", Long.MAX_VALUE);
    row.put("nan", Double.NaN);
    row.put("inf", Double.POSITIVE_INFINITY);
    row.put("d", 1.25d);
    BigDecimal exact = new BigDecimal("123456789012345678901234567890.1234500");
    row.put("bd", exact);
    row.put("date", LocalDate.of(2026, 10, 8));
    row.put("ts", LocalDateTime.of(2026, 10, 8, 12, 30, 0, 123456789));
    row.put("inst", Instant.ofEpochSecond(1791541800L, 987654321));
    row.put("empty", null);
    List<Field> fields = List.of(column());
    ReadResult input = new ReadResult(fields, List.of(row), true, "COMPLETE", 0L);

    Classification classification = PreviewCacheValueCodec.freeze(input);

    assertThat(classification.kind()).isEqualTo(OutcomeKind.STOREABLE);
    assertThat(classification.storageEligible()).isTrue();
    Payload payload = classification.payload();
    assertThat(payload.fields()).containsExactly(column());
    assertThat(payload.fields().get(0).name()).isEqualTo("v");
    assertThat(payload.fields().get(0).type()).isEqualTo(ValueType.STRING);
    assertThat(payload.fields().get(0).nativeType()).isEqualTo("VARCHAR(64)");
    assertThat(payload.fields().get(0).nullable()).isFalse();
    assertThat(payload.truncated()).isTrue();
    assertThat(payload.completeness()).isEqualTo("COMPLETE");
    assertThat(payload.elapsedMs()).isZero(); // legal 0ms is preserved, never recomputed
    Map<String, Object> frozenRow = payload.rows().get(0);
    assertThat(frozenRow.keySet()).containsExactly(
        "s", "b", "i", "l", "nan", "inf", "d", "bd", "date", "ts", "inst", "empty");
    assertThat(frozenRow.get("s")).isEqualTo("文本值");
    assertThat(frozenRow.get("b")).isEqualTo(Boolean.TRUE);
    assertThat(frozenRow.get("i")).isEqualTo(42);
    assertThat(frozenRow.get("l")).isEqualTo(Long.MAX_VALUE);
    assertThat((Double) frozenRow.get("nan")).isNaN();
    assertThat((Double) frozenRow.get("inf")).isInfinite();
    assertThat(frozenRow.get("d")).isEqualTo(1.25d);
    assertThat(frozenRow.get("bd")).isSameAs(exact); // immutable scalar shared; scale/precision untouched
    assertThat(((BigDecimal) frozenRow.get("bd")).scale()).isEqualTo(exact.scale());
    assertThat(frozenRow.get("date")).isEqualTo(LocalDate.of(2026, 10, 8));
    assertThat(frozenRow.get("ts")).isEqualTo(LocalDateTime.of(2026, 10, 8, 12, 30, 0, 123456789));
    assertThat(frozenRow.get("inst")).isEqualTo(Instant.ofEpochSecond(1791541800L, 987654321));
    assertThat(frozenRow.get("empty")).isNull(); // legal null cell survives, not rejected
  }

  /** Empty rows list is a legal storable result; no conservative rejection of normal shapes. */
  @Test
  void emptyRowsResultIsStorable() {
    ReadResult input = new ReadResult(List.of(column()), List.of(), false, null, 0L);
    Classification classification = PreviewCacheValueCodec.freeze(input);
    assertThat(classification.kind()).isEqualTo(OutcomeKind.STOREABLE);
    assertThat(classification.payload().rows()).isEmpty();
    assertThat(classification.payload().completeness()).isNull();
  }

  /** Mutating the input lists/rows after the call never affects the frozen payload. */
  @Test
  void freezesCopyIsolatingInputMutationsAfterCall() {
    List<Map<String, Object>> mutableRows = new ArrayList<>();
    LinkedHashMap<String, Object> first = new LinkedHashMap<>();
    first.put("a", "1");
    first.put("b", 2);
    LinkedHashMap<String, Object> second = new LinkedHashMap<>();
    second.put("a", "x");
    mutableRows.add(first);
    mutableRows.add(second);
    List<Field> mutableFields = new ArrayList<>();
    mutableFields.add(column());
    ReadResult input = new ReadResult(mutableFields, mutableRows, false, null, 17L);

    Classification classification = PreviewCacheValueCodec.freeze(input);
    assertThat(classification.kind()).isEqualTo(OutcomeKind.STOREABLE);

    // Mutate every input structure after the call returned.
    mutableRows.add(Map.of("a", "intruder"));
    mutableRows.remove(0);
    first.put("a", "mutated");
    first.put("c", 3);
    first.remove("b");
    mutableFields.add(new Field("ghost", ValueType.STRING, null, true));

    Payload payload = classification.payload();
    assertThat(payload.fields()).containsExactly(column());
    assertThat(payload.rows()).hasSize(2);
    assertThat(payload.rows().get(0).keySet()).containsExactly("a", "b"); // key order and content intact
    assertThat(payload.rows().get(0).get("a")).isEqualTo("1");
    assertThat(payload.rows().get(0).get("b")).isEqualTo(2);
    assertThat(payload.rows().get(1).get("a")).isEqualTo("x");
    assertThat(payload.elapsedMs()).isEqualTo(17L);
  }

  /** Two projections use distinct containers, reject writes, and never affect each other or the snapshot. */
  @Test
  void projectionsAreIndependentNewContainersAndRejectWrites() {
    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
    row.put("a", "keep");
    row.put("bd", new BigDecimal("1.10"));
    ReadResult input = new ReadResult(List.of(column()), List.of(row), false, null, 3L);
    Payload payload = PreviewCacheValueCodec.freeze(input).payload();

    ReadResult firstResponse = payload.toResponse();
    ReadResult secondResponse = payload.toResponse();

    // New containers on every projection: list identities differ, row container identities differ.
    assertThat(firstResponse).isNotSameAs(secondResponse);
    assertThat(firstResponse.rows()).isNotSameAs(secondResponse.rows());
    assertThat(firstResponse.fields()).isNotSameAs(secondResponse.fields());
    assertThat(firstResponse.rows().get(0)).isNotSameAs(secondResponse.rows().get(0));
    assertThat(firstResponse.rows().get(0)).isNotSameAs(payload.rows().get(0));
    // Values still equal, key order and nulls preserved, five components equal.
    assertThat(firstResponse.rows()).isEqualTo(secondResponse.rows());
    assertThat(firstResponse.rows()).isEqualTo(payload.rows());
    assertThat(firstResponse.fields()).isEqualTo(payload.fields());
    assertThat(firstResponse.truncated()).isFalse();
    assertThat(firstResponse.completeness()).isNull();
    assertThat(firstResponse.elapsedMs()).isEqualTo(3L);
    // Whitelist immutable scalars and immutable Field records may be shared by reference.
    assertThat(firstResponse.rows().get(0).get("bd")).isSameAs(payload.rows().get(0).get("bd"));
    assertThat(firstResponse.fields().get(0)).isSameAs(payload.fields().get(0));

    // Write attempts are rejected everywhere.
    assertThatThrownBy(() -> payload.rows().add(Map.of())).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> payload.rows().get(0).put("a", "w")).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> payload.fields().add(column())).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> firstResponse.rows().add(Map.of())).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> firstResponse.rows().get(0).put("a", "w")).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> firstResponse.fields().add(column())).isInstanceOf(UnsupportedOperationException.class);

    // One response cannot affect the other response or the frozen snapshot.
    assertThat(payload.rows().get(0).get("a")).isEqualTo("keep");
    assertThat(secondResponse.rows().get(0).get("a")).isEqualTo("keep");
  }

  /** No public construction path bypasses the whitelist check and the defensive freeze. */
  @Test
  void payloadAndClassificationHaveNoPublicConstructor() {
    assertThat(Payload.class.getConstructors()).isEmpty();
    assertThat(Classification.class.getConstructors()).isEmpty();
  }
}
