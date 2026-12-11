package com.gmweb.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.JoinDescribeResult.KeyEvidence;
import com.gmweb.routing.JoinDescribeResult.SideEvidence;
import com.gmweb.routing.JoinKeyCodec.KeySpec;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Falsifiable contract of the join key encoder (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §4).
 *
 * <p>The point of every case here is that a wrong encoder would merge two values that must stay different, or split two
 * values that must stay equal. The comparison uses the encoder's own bytes, and each case is built so that the mistake
 * it forbids really could occur: a tag collision, a lost scale, a truncated instant, a forged field boundary or a null
 * that was quietly encoded would all make one of these assertions fail.</p>
 */
class JoinKeyCodecTest {

  @Test void numberOneAndTheStringOneNeverShareAKey() {
    byte[] number = JoinKeyCodec.encode(spec(ValueType.INTEGER), row("k", 1L));
    byte[] text = JoinKeyCodec.encode(spec(ValueType.STRING), row("k", "1"));

    assertThat(number).isNotEqualTo(text);
    assertThat(hex(number[0])).isNotEqualTo(hex(text[0]));
    assertThat(JoinKeyCodec.encode(spec(ValueType.INTEGER), row("k", 1L)))
        .isEqualTo(JoinKeyCodec.encode(spec(ValueType.INTEGER), row("k", 1L)));
    assertThat(JoinKeyCodec.encode(spec(ValueType.STRING), row("k", "1")))
        .isNotEqualTo(JoinKeyCodec.encode(spec(ValueType.STRING), row("k", "01")));
  }

  @Test void decimalScaleStaysPartOfTheKey() {
    KeySpec spec = spec(ValueType.DECIMAL);

    assertThat(JoinKeyCodec.encode(spec, row("k", new BigDecimal("1.50"))))
        .isEqualTo(JoinKeyCodec.encode(spec, row("k", new BigDecimal("1.50"))));
    assertThat(JoinKeyCodec.encode(spec, row("k", new BigDecimal("1.50"))))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", new BigDecimal("1.5"))));
    // The MySQL decimal channel delivers plain text; it must land on the very same key as the equal BigDecimal.
    assertThat(JoinKeyCodec.encode(spec, row("k", "1.50")))
        .isEqualTo(JoinKeyCodec.encode(spec, row("k", new BigDecimal("1.50"))));
    assertThat(JoinKeyCodec.encode(spec, row("k", new BigDecimal("2.00"))))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", new BigDecimal("2"))));
  }

  @Test void largeIntegersStayExactAndCanonical() {
    KeySpec spec = spec(ValueType.INTEGER);
    BigInteger low = new BigInteger("9007199254740992");
    BigInteger high = new BigInteger("9007199254740993");

    assertThat(JoinKeyCodec.encode(spec, row("k", low))).isNotEqualTo(JoinKeyCodec.encode(spec, row("k", high)));
    assertThat(JoinKeyCodec.encode(spec, row("k", low)))
        .isEqualTo(JoinKeyCodec.encode(spec, row("k", low.toString())));
    assertThat(JoinKeyCodec.encode(spec, row("k", 0L))).isEqualTo(JoinKeyCodec.encode(spec, row("k", "-0")));
    assertThat(JoinKeyCodec.encode(spec, row("k", 7L))).isEqualTo(JoinKeyCodec.encode(spec, row("k", "007")));
  }

  @Test void multiByteStringsAreLengthPrefixedAndStayDistinct() {
    KeySpec spec = spec(ValueType.STRING);

    assertThat(JoinKeyCodec.encode(spec, row("k", "玩家甲")))
        .isEqualTo(JoinKeyCodec.encode(spec, row("k", "玩家甲")));
    assertThat(JoinKeyCodec.encode(spec, row("k", "玩家甲")))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", "玩家乙")));
    // Same letters, different case and no trimming: a folded or trimmed key would collapse these two.
    assertThat(JoinKeyCodec.encode(spec, row("k", "Ab"))).isNotEqualTo(JoinKeyCodec.encode(spec, row("k", "ab")));
    assertThat(JoinKeyCodec.encode(spec, row("k", "ab"))).isNotEqualTo(JoinKeyCodec.encode(spec, row("k", " ab")));
    // A payload that looks like a tag byte cannot be re-read as one.
    assertThat(JoinKeyCodec.encode(spec, row("k", "jk"))).isNotEqualTo(JoinKeyCodec.encode(spec, row("k", "jk")));
  }

  @Test void compositeKeysAreSelfDelimitingSoFieldBoundariesCannotBeForged() {
    KeySpec pair = new KeySpec(List.of("a", "b"), List.of(ValueType.STRING, ValueType.STRING));

    assertThat(JoinKeyCodec.encode(pair, with(row("a", "x"), "b", "y")))
        .isEqualTo(JoinKeyCodec.encode(pair, with(row("a", "x"), "b", "y")));
    assertThat(JoinKeyCodec.encode(pair, with(row("a", "x"), "b", "y")))
        .isNotEqualTo(JoinKeyCodec.encode(pair, with(row("a", "xy"), "b", "")));
    assertThat(JoinKeyCodec.encode(pair, with(row("a", "x"), "b", "y")))
        .isNotEqualTo(JoinKeyCodec.encode(pair, with(row("a", "x"), "b", "yy")));
  }

  @Test void dateTimeKeepsFullNanosecondPrecisionAndNormalizesBothChannels() {
    KeySpec spec = spec(ValueType.DATETIME);
    Instant base = Instant.parse("2026-10-04T04:00:00Z");

    assertThat(JoinKeyCodec.encode(spec, row("k", base)))
        .isEqualTo(JoinKeyCodec.encode(spec, row("k", "2026-10-04T04:00:00Z")));
    // The deliberate difference from the accepted dedup encoder: sub-millisecond instants are never truncated together,
    // so two distinct instants can never be judged equal.
    assertThat(JoinKeyCodec.encode(spec, row("k", base.plusNanos(1))))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", base)));
    assertThat(JoinKeyCodec.encode(spec, row("k", base.plusNanos(1_000))))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", base)));
    assertThat(JoinKeyCodec.encode(spec, row("k", base)))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", base.plusMillis(1))));
  }

  @Test void aDateKeyIsALocalDateAndNeverAnInstant() {
    KeySpec spec = spec(ValueType.DATE);

    assertThat(JoinKeyCodec.encode(spec, row("k", LocalDate.parse("2026-10-04"))))
        .isEqualTo(JoinKeyCodec.encode(spec, row("k", "2026-10-04")));
    assertThat(JoinKeyCodec.encode(spec, row("k", "2026-10-04")))
        .isNotEqualTo(JoinKeyCodec.encode(spec, row("k", "2026-10-05")));
  }

  @Test void aNullOrAbsentKeyValueIsNeverEncodedAndSoNeverMatches() {
    KeySpec spec = spec(ValueType.STRING);

    assertThat(JoinKeyCodec.encode(spec, row("k", null))).isNull();
    assertThat(JoinKeyCodec.encode(spec, new LinkedHashMap<>())).isNull();
    assertThat(JoinKeyCodec.encode(spec, null)).isNull();
    // The deliberate difference from the accepted dedup encoder: an empty string is a real value, not an absent one.
    assertThat(JoinKeyCodec.encode(spec, row("k", ""))).isNotNull();
    KeySpec pair = new KeySpec(List.of("a", "b"), List.of(ValueType.STRING, ValueType.STRING));
    assertThat(JoinKeyCodec.encode(pair, row("a", "x"))).isNull();
    assertThat(JoinKeyCodec.encode(pair, with(row("a", "x"), "b", null))).isNull();
  }

  @Test void aBooleanKeyStaysInItsOwnChannel() {
    assertThat(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", true)))
        .isEqualTo(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", 1L)));
    assertThat(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", true)))
        .isNotEqualTo(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", false)));
    assertThat(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", "true")))
        .isEqualTo(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", true)));
    // A boolean is never a number key: the tags differ, so the two can never meet in the hash table.
    assertThat(JoinKeyCodec.encode(spec(ValueType.BOOLEAN), row("k", true)))
        .isNotEqualTo(JoinKeyCodec.encode(spec(ValueType.INTEGER), row("k", 1L)));
  }

  @Test void aValueOutsideTheAdmittedChannelIsRefusedInsteadOfGuessed() {
    assertThat(catchThrowable(() -> JoinKeyCodec.encode(spec(ValueType.STRING), row("k", 7L))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void theKeySpecificationComesOnlyFromProvenProjectionKeyColumns() {
    assertThat(JoinKeyCodec.of(evidence(ValueType.STRING, "player_id", true)).physical())
        .containsExactly("player_id");
    // A key position describe never proved to be a real SELECT output column is refused, not silently skipped.
    assertThat(catchThrowable(() -> JoinKeyCodec.of(evidence(ValueType.STRING, "player_id", false))))
        .isInstanceOf(IllegalArgumentException.class);
    // A non-scalar key category can never become a join key.
    assertThat(catchThrowable(() -> JoinKeyCodec.of(evidence(ValueType.OBJECT, "player_id", true))))
        .isInstanceOf(IllegalArgumentException.class);
    // No key evidence at all is refused before any row query.
    assertThat(catchThrowable(() -> JoinKeyCodec.of(new SideEvidence(JoinContract.Side.LEFT,
        JoinDescribeResult.SIDE_DESCRIBED, 1, 1, 0, 2, 1L, null, List.of(), List.of()))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---------------------------------------------------------------- fixtures

  private static KeySpec spec(ValueType type) { return new KeySpec(List.of("k"), List.of(type)); }

  private static Map<String, Object> row(String column, Object value) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put(column, value);
    return row;
  }

  private static Map<String, Object> with(Map<String, Object> row, String column, Object value) {
    row.put(column, value);
    return row;
  }

  private static SideEvidence evidence(ValueType type, String column, boolean resultColumn) {
    List<KeyEvidence> keys = List.of(new KeyEvidence(0, "k", column, type, type, null, true, resultColumn));
    return new SideEvidence(JoinContract.Side.LEFT, JoinDescribeResult.SIDE_DESCRIBED, 1, 1, 0, 1, 1L, null, keys,
        List.of(new Field(column, type, null, true)));
  }

  private static String hex(byte value) { return String.format("%02x", value); }
}
