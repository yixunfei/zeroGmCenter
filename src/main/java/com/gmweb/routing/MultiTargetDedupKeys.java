package com.gmweb.routing;

import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetFieldSets.TargetFieldSets;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetRejection.Code;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Plan-level explicit-key dedup of one ORDERED + EXPLICIT_KEY execution (design r6 §3.3). One shared
 * {@link State} lives for exactly one plan/execution: it is created after a successful describe, handed to the
 * ordered merge (probe path) and the commit path together, and is never reset per target, route, probe or output
 * page.
 *
 * <p>Every key field is encoded as a 1-byte type tag, a 4-byte big-endian length and the type payload, and the
 * fields are concatenated in request key order (design §3.3.1): the tag comes from the column type admitted under
 * the §1.2 type table at describe time - never from a runtime class guessed mid-read - and a SQL NULL and a
 * missing row mapping share the single ABSENT encoding while an empty string stays a distinct key. The encoding is
 * reversible and length-prefixed: no separator joining, no hash digest as equality, no whole-row text, no double.
 * A DECIMAL payload keeps its scale and unscaled value without numeric normalization.</p>
 *
 * <p>The seen-key budget is part of the exact-fit budget ladder: at most {@link #MAX_SEEN_KEYS} distinct keys and
 * {@link #MAX_SEEN_KEY_BYTES} cumulative encoded bytes; exact-fit admits, one more key or byte is a stable
 * {@code MULTI_TARGET_BUDGET} rejection at the ordinal of the triggering row, and old keys are never evicted to
 * bypass the cap.</p>
 */
final class MultiTargetDedupKeys {

  static final int MAX_SEEN_KEYS = 4096;
  static final int MAX_SEEN_KEY_BYTES = 1_048_576;

  private static final byte ABSENT = 0x00;
  private static final byte STRING = 0x01;
  private static final byte INTEGER = 0x02;
  private static final byte DECIMAL = 0x03;
  private static final byte BOOLEAN = 0x04;
  private static final byte DATE = 0x05;
  private static final byte DATETIME = 0x06;

  private static final DateTimeFormatter DATETIME_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private MultiTargetDedupKeys() {}

  /**
   * One target's key encoding spec: the physical key columns in request key order plus the admitted scalar type of
   * each column, resolved once from the frozen describe evidence before any lease or row query.
   */
  record TargetKeys(List<String> physical, List<ValueType> types) {}

  /**
   * Builds the shared dedup state of one execution, or {@code null} when the plan dedups nothing (dedup=NONE), in
   * which case the ordered merge and the commit path keep their accepted byte-for-byte behavior. A missing or
   * non-scalar key column in the frozen evidence is a describe-stage failure surfacing as CONTRACT_MISMATCH here.
   */
  static State of(Plan plan, List<TargetFieldSets> sets, List<TargetEvidence> evidence) {
    if (plan.dedup() != DedupMode.EXPLICIT_KEY) return null;
    List<TargetKeys> keys = new ArrayList<>(plan.targetCount());
    for (int ordinal = 0; ordinal < plan.targetCount(); ordinal++) {
      List<String> physical = sets.get(ordinal).dedupPhysical();
      List<ValueType> types = new ArrayList<>(physical.size());
      for (String column : physical) types.add(admittedType(plan, evidence.get(ordinal), column));
      keys.add(new TargetKeys(List.copyOf(physical), List.copyOf(types)));
    }
    return new State(plan, List.copyOf(keys));
  }

  private static ValueType admittedType(Plan plan, TargetEvidence evidence, String physical) {
    for (ColumnEvidence column : evidence.columns())
      if (physical.equals(column.physicalName()) && column.resultReturned()
          && MultiTargetTypeAdmission.scalarKey(column.valueType()))
        return column.valueType();
    throw MultiTargetReadSupport.mismatch(plan, evidence.ordinal());
  }

  /**
   * Encodes one row into its reversible dedup key for this target. A row missing a key column and a row holding a
   * SQL NULL for it encode identically (ABSENT); the row itself is the describe-verified physical mapping.
   */
  static byte[] encode(TargetKeys keys, Map<String, Object> row) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int index = 0; index < keys.physical().size(); index++) {
      String column = keys.physical().get(index);
      boolean present = row != null && row.containsKey(column);
      writeField(out, keys.types().get(index), present ? row.get(column) : null);
    }
    return out.toByteArray();
  }

  private static void writeField(ByteArrayOutputStream out, ValueType type, Object value) {
    if (value == null) {
      out.write(ABSENT);
      writeLength(out, 0);
      return;
    }
    byte[] payload = switch (type) {
      case STRING -> string(value).getBytes(StandardCharsets.UTF_8);
      case INTEGER -> integerText(value).getBytes(StandardCharsets.US_ASCII);
      case DECIMAL -> decimalPayload(value);
      case BOOLEAN -> new byte[] {(byte) (bool(value) ? 1 : 0)};
      case DATE -> dateText(value).getBytes(StandardCharsets.US_ASCII);
      case DATETIME -> datetimeText(value).getBytes(StandardCharsets.US_ASCII);
      default -> throw new IllegalArgumentException("non-scalar dedup key type: " + type);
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
      default -> throw new IllegalArgumentException("non-scalar dedup key type: " + type);
    };
  }

  private static void writeLength(ByteArrayOutputStream out, int length) {
    out.write((byte) (length >>> 24));
    out.write((byte) (length >>> 16));
    out.write((byte) (length >>> 8));
    out.write((byte) length);
  }

  private static String string(Object value) {
    if (value instanceof String text) return text;
    throw new IllegalArgumentException("STRING dedup key channel: " + value.getClass());
  }

  /** Canonical decimal integer text: no leading '+', no extra leading zeros, -0 normalized to 0. */
  private static String integerText(Object value) {
    if (value instanceof BigInteger number) return number.toString();
    if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
      return value.toString();
    if (value instanceof String text) return new BigInteger(text).toString();
    throw new IllegalArgumentException("INTEGER dedup key channel: " + value.getClass());
  }

  /** Scale (int32 big-endian) plus the canonical plain decimal text of the unscaled value; never a double. */
  private static byte[] decimalPayload(Object value) {
    BigDecimal decimal = decimal(value);
    byte[] unscaled = decimal.unscaledValue().toString().getBytes(StandardCharsets.US_ASCII);
    ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES + unscaled.length).order(ByteOrder.BIG_ENDIAN);
    buffer.putInt(decimal.scale());
    buffer.put(unscaled);
    return buffer.array();
  }

  private static BigDecimal decimal(Object value) {
    if (value instanceof BigDecimal decimal) return decimal;
    if (value instanceof BigInteger number) return new BigDecimal(number);
    if (value instanceof String text) return new BigDecimal(text);
    if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
      return BigDecimal.valueOf(((Number) value).longValue());
    throw new IllegalArgumentException("DECIMAL dedup key channel: " + value.getClass());
  }

  private static boolean bool(Object value) {
    if (value instanceof Boolean flag) return flag;
    throw new IllegalArgumentException("BOOLEAN dedup key channel: " + value.getClass());
  }

  private static String dateText(Object value) {
    if (value instanceof LocalDate date) return date.toString();
    if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
    if (value instanceof String text) return text;
    throw new IllegalArgumentException("DATE dedup key channel: " + value.getClass());
  }

  /** UTC fixed-millisecond text (yyyy-MM-ddTHH:MM:SS.sssZ); sub-millisecond precision is truncated. */
  private static String datetimeText(Object value) {
    Instant instant;
    if (value instanceof Instant moment) instant = moment;
    else if (value instanceof java.sql.Timestamp timestamp) instant = timestamp.toInstant();
    else if (value instanceof String text) instant = Instant.parse(text);
    else throw new IllegalArgumentException("DATETIME dedup key channel: " + value.getClass());
    return DATETIME_FORMAT.format(instant);
  }

  /**
   * The shared seen-key state of one execution. {@link #firstSeen} is the single dedup decision point of both the
   * commit path and the probe path: a first-seen key is admitted into {@code seen} (charging the key budget), a
   * repeated key drops the whole row while its raw-side billing, already charged by the fetch, stays untouched.
   */
  static final class State {
    private final Plan plan;
    private final List<TargetKeys> keys;
    private final Map<ByteBuffer, Boolean> seen = new HashMap<>();
    private long keyBytes;
    private long dropped;
    private long probeDropped;

    private State(Plan plan, List<TargetKeys> keys) {
      this.plan = plan;
      this.keys = keys;
    }

    /**
     * Decides the fate of one row of this target: true when its encoded key is first-seen (the key is admitted and
     * the row may be committed or prove {@code hasMore}), false when the key repeats (the row is dropped raw-only,
     * counted on the commit or the probe side respectively). Admitting beyond the key-count or key-byte cap is a
     * BUDGET rejection at this ordinal.
     */
    boolean firstSeen(int ordinal, Map<String, Object> row, boolean probe) {
      byte[] encoded = encode(keys.get(ordinal), row);
      ByteBuffer key = ByteBuffer.wrap(encoded);
      if (seen.containsKey(key)) {
        if (probe) probeDropped++;
        else dropped++;
        return false;
      }
      if (seen.size() >= MAX_SEEN_KEYS || keyBytes + encoded.length > MAX_SEEN_KEY_BYTES)
        throw MultiTargetReadSupport.rejection(Code.BUDGET, plan, ordinal, null);
      seen.put(key, Boolean.TRUE);
      keyBytes += encoded.length;
      return true;
    }

    long seenKeys() { return seen.size(); }

    long seenKeyBytes() { return keyBytes; }

    /** Rows dropped as duplicates on the commit path (they still counted raw). */
    long dropped() { return dropped; }

    /** Candidate rows dropped as duplicates on the probe path (they still counted raw, never output). */
    long probeDropped() { return probeDropped; }
  }
}
