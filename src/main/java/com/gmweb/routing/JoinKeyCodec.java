package com.gmweb.routing;

import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.JoinDescribeResult.KeyEvidence;
import com.gmweb.routing.JoinDescribeResult.SideEvidence;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Join key encoding of one side (H06-BOUNDED-JOIN-EXECUTION R1, design R3 §4).
 *
 * <p>Every key field is encoded as {@code tag(1B) || length(4B big endian) || payload} and the fields are
 * concatenated in the frozen {@code keyFields} order with no separator. The encoding is injective by construction:
 * the tag comes from the type the describe stage admitted for that very column - never from a runtime class guessed
 * mid-read - and the payload is preceded by its byte length, so no payload byte can ever be re-read as a tag, a length
 * or a separator. A number {@code 1} (INTEGER tag) and the string {@code "1"} (STRING tag) therefore live in disjoint
 * encoding spaces and can never be equal, and a DECIMAL payload carries its scale next to its unscaled value, so
 * {@code 1.50} (unscaled 150, scale 2) and {@code 1.5} (unscaled 15, scale 1) never share a key.</p>
 *
 * <p>Two deliberate differences from the accepted dedup encoder {@link MultiTargetDedupKeys}, which this class does
 * not touch: a DATETIME payload is {@link Instant#toString()} - UTC ISO-8601 with full nanosecond precision - because
 * truncating to milliseconds would judge two different instants equal, and a null or missing key value is
 * <em>not encoded at all</em> ({@link #encode} answers {@code null}) because a join pairs values while a dedup merges
 * them: a null key matches nothing, not even another null.</p>
 *
 * <p>The only columns this codec ever reads are the physical key columns the describe stage proved to be members of
 * that side's real SELECT output ({@link KeyEvidence#resultColumn()}); a key position outside the frozen evidence is a
 * contract refusal, not a silently skipped field.</p>
 */
final class JoinKeyCodec {

  private static final byte STRING = 0x01;
  private static final byte INTEGER = 0x02;
  private static final byte DECIMAL = 0x03;
  private static final byte BOOLEAN = 0x04;
  private static final byte DATE = 0x05;
  private static final byte DATETIME = 0x06;

  private JoinKeyCodec() {}

  /**
   * One side's key encoding specification: the physical key columns in the frozen key order plus the admitted scalar
   * type of each column, both taken from the single {@code fields()} call the describe stage really made.
   */
  record KeySpec(List<String> physical, List<ValueType> types) {
    KeySpec {
      physical = List.copyOf(physical);
      types = List.copyOf(types);
    }
  }

  /**
   * The key specification of one described side. Positions, names and types come from the frozen key evidence in
   * request order; a side whose key evidence is empty, wider than the design's 1..3 positions, or carries a column
   * that is not part of that side's real SELECT output cannot be encoded and is refused here, before any row query.
   */
  static KeySpec of(SideEvidence evidence) {
    if (evidence == null || evidence.keys() == null || evidence.keys().isEmpty()
        || evidence.keys().size() > JoinContract.MAX_KEY_FIELDS) {
      throw new IllegalArgumentException("关联键证据必须存在且宽度为 1..3");
    }
    String[] physical = new String[evidence.keys().size()];
    ValueType[] types = new ValueType[evidence.keys().size()];
    for (int position = 0; position < evidence.keys().size(); position++) {
      KeyEvidence key = evidence.keys().get(position);
      if (key == null || key.position() != position || key.physicalName() == null || key.physicalName().isBlank()
          || !key.resultColumn() || !scalar(key.physicalType())) {
        throw new IllegalArgumentException("关联键证据必须逐位对应真实投影列");
      }
      physical[position] = key.physicalName();
      types[position] = key.physicalType();
    }
    return new KeySpec(List.of(physical), List.of(types));
  }

  /** Only the exactly comparable categories of design R3 §1.3 can ever become a join key. */
  private static boolean scalar(ValueType type) {
    return type == ValueType.STRING || type == ValueType.INTEGER || type == ValueType.DECIMAL
        || type == ValueType.BOOLEAN || type == ValueType.DATE || type == ValueType.DATETIME;
  }

  /**
   * The encoded key of one physical row, or {@code null} when any key position is SQL NULL or absent from the row.
   * A {@code null} answer is the design's "this row cannot match anything" fact: the build side does not insert it and
   * the probe side treats it as unmatched, so {@code null = null} never pairs.
   */
  static byte[] encode(KeySpec keys, Map<String, Object> row) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int position = 0; position < keys.physical().size(); position++) {
      String column = keys.physical().get(position);
      if (row == null || !row.containsKey(column) || row.get(column) == null) return null;
      writeField(out, keys.types().get(position), row.get(column));
    }
    return out.toByteArray();
  }

  private static void writeField(ByteArrayOutputStream out, ValueType type, Object value) {
    byte[] payload = switch (type) {
      case STRING -> string(value).getBytes(StandardCharsets.UTF_8);
      case INTEGER -> integerText(value).getBytes(StandardCharsets.US_ASCII);
      case DECIMAL -> decimalPayload(value);
      case BOOLEAN -> new byte[] {(byte) (bool(value) ? 1 : 0)};
      case DATE -> dateText(value).getBytes(StandardCharsets.US_ASCII);
      case DATETIME -> datetimeText(value).getBytes(StandardCharsets.US_ASCII);
      default -> throw new IllegalArgumentException("非标量关联键类型: " + type);
    };
    out.write(tag(type));
    writeLength(out, payload.length);
    out.write(payload, 0, payload.length);
  }

  private static byte tag(ValueType type) {
    return switch (type) {
      case STRING -> STRING;
      case INTEGER -> INTEGER;
      case DECIMAL -> DECIMAL;
      case BOOLEAN -> BOOLEAN;
      case DATE -> DATE;
      case DATETIME -> DATETIME;
      default -> throw new IllegalArgumentException("非标量关联键类型: " + type);
    };
  }

  private static void writeLength(ByteArrayOutputStream out, int length) {
    out.write((byte) (length >>> 24));
    out.write((byte) (length >>> 16));
    out.write((byte) (length >>> 8));
    out.write((byte) length);
  }

  /** Raw UTF-8 bytes: no trimming, no case folding, no Unicode normalization, so two spellings stay two keys. */
  private static String string(Object value) {
    if (value instanceof String text) return text;
    throw new IllegalArgumentException("STRING 关联键通道: " + value.getClass());
  }

  /**
   * Canonical decimal integer text: no leading {@code +}, no extra leading zeros, {@code -0} normalized to {@code 0}.
   * The unsigned MySQL channel arrives as a {@link BigInteger} and a value beyond the safe integer range arrives as its
   * own decimal text; both are compared as exact integers and never as a {@code double}.
   */
  private static String integerText(Object value) {
    if (value instanceof BigInteger number) return number.toString();
    if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
      return value.toString();
    if (value instanceof String text) return new BigInteger(text.trim()).toString();
    throw new IllegalArgumentException("INTEGER 关联键通道: " + value.getClass());
  }

  /** Scale (int32 big endian) plus the canonical plain text of the unscaled value; never a double, never stripped. */
  private static byte[] decimalPayload(Object value) {
    BigDecimal decimal = decimal(value);
    byte[] unscaled = decimal.unscaledValue().toString().getBytes(StandardCharsets.US_ASCII);
    ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES + unscaled.length).order(ByteOrder.BIG_ENDIAN);
    buffer.putInt(decimal.scale());
    buffer.put(unscaled);
    return buffer.array();
  }

  private static BigDecimal decimal(Object value) {
    if (value instanceof BigDecimal number) return number;
    if (value instanceof BigInteger number) return new BigDecimal(number);
    if (value instanceof String text) return new BigDecimal(text.trim());
    if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
      return BigDecimal.valueOf(((Number) value).longValue());
    throw new IllegalArgumentException("DECIMAL 关联键通道: " + value.getClass());
  }

  private static boolean bool(Object value) {
    if (value instanceof Boolean flag) return flag;
    if (value instanceof Number number) {
      if (number.longValue() == 0L) return false;
      if (number.longValue() == 1L) return true;
    }
    if (value instanceof String text) {
      if ("1".equals(text) || "true".equalsIgnoreCase(text)) return true;
      if ("0".equals(text) || "false".equalsIgnoreCase(text)) return false;
    }
    throw new IllegalArgumentException("BOOLEAN 关联键通道: " + value.getClass());
  }

  /** ISO local date text; a DATE key is a local date and never a server-zone-converted instant. */
  private static String dateText(Object value) {
    if (value instanceof LocalDate date) return date.toString();
    if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
    if (value instanceof String text) return LocalDate.parse(text.trim()).toString();
    throw new IllegalArgumentException("DATE 关联键通道: " + value.getClass());
  }

  /**
   * Full-precision UTC instant text. Both sides are normalized to the same instant before comparison and the nanosecond
   * field is never truncated, so two distinct instants can never be judged equal - the deliberate difference from the
   * accepted dedup encoder's fixed-millisecond text.
   */
  private static String datetimeText(Object value) {
    Instant instant;
    if (value instanceof Instant moment) instant = moment;
    else if (value instanceof java.sql.Timestamp timestamp) instant = timestamp.toInstant();
    else if (value instanceof String text) instant = Instant.parse(text.trim());
    else throw new IllegalArgumentException("DATETIME 关联键通道: " + value.getClass());
    return instant.toString();
  }
}
