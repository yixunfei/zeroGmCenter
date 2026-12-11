package com.gmweb.routing.cache;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * H07-PREVIEW-CACHE-VALUE-CODEC: freezes an already-authorized and already-masked
 * {@link ReadResult} into an immutable in-memory payload and classifies the payload
 * against the storage limits agreed in H07-PREVIEW-CACHE-DESIGN-r9 §5.1/§5.5.
 *
 * <p>Value domain (exact class check, no widening): {@code null}, {@link String},
 * {@link Boolean}, {@link Integer}, {@link Long}, {@link Double}, exactly
 * {@link BigDecimal} (subclasses rejected), {@link LocalDate}, {@link LocalDateTime},
 * {@link Instant}. Any other object — unknown {@link Number}, arrays, collections,
 * business objects — is out of domain and never shared (outcome O3). The caller keeps
 * its own legal response; the codec never attaches a foreign object to any result,
 * cause, diagnostic or log, and never calls {@code toString()} on scanned values.
 *
 * <p>Outcomes (design §5.5; three explicit kinds, never one boolean):
 * <ul>
 *   <li>O1 {@link OutcomeKind#STOREABLE}: all values in domain, rows and measured
 *       bytes within limits — payload provided, {@code storageEligible=true}.</li>
 *   <li>O2 {@link OutcomeKind#SHARE_ONLY}: all values in domain but a storage limit is
 *       exceeded — the complete payload is still provided ({@code storageEligible=false});
 *       rows are never truncated, precision is never lost, failure is never reported.</li>
 *   <li>O3 {@link OutcomeKind#NOT_SHAREABLE}: at least one value out of domain — no
 *       shareable payload is provided ({@code payload()} is absent/null). Exceeding a
 *       limit does not stop the domain scan: an out-of-domain value in the last row
 *       still yields O3, never O2.</li>
 * </ul>
 *
 * <p>Malformed input (null ReadResult / fields / rows / row container / null field
 * entry / non-string row key) raises {@link IllegalArgumentException}; a legal
 * {@code null} cell value is never malformed. No auto-repair is attempted.
 *
 * <p>Freeze semantics: the fields list, the rows list and every row map are defensively
 * copied and then wrapped unmodifiable ({@code unmodifiableMap(new LinkedHashMap<>(row))}
 * — never {@code Map.copyOf}, which would reject legal null values). Row order, in-row
 * key order, null values and the full {@link Field} tuple (name/type/nativeType/nullable)
 * are preserved. The {@code ReadResult} five components
 * fields/rows/truncated/completeness/elapsedMs are preserved as-is; {@code elapsedMs=0}
 * is legal and is never recomputed into a cache-hit time. Mutating the input lists/rows
 * after this call returns never affects the frozen payload. No snapshot of concurrent
 * writes during the call is promised.
 *
 * <p>Byte accounting (deterministic logical-encoding budget, documented; it is not the
 * JVM heap footprint nor a JSON serialization size): fixed-size type tags and 4-byte
 * big-endian length prefixes. ReadResult = 1B truncated + fieldsEnc + 4B row count +
 * Σ rowEnc + completeness(1B null tag, or 1B tag + 4B length + UTF-8 bytes) + 8B elapsedMs.
 * fieldsEnc = 4B count + per field: name(4B len + UTF-8, 1B null tag) + 4B type ordinal
 * + nativeType(same encoding as name) + 1B nullable. rowEnc = 4B entry count + per entry:
 * key(4B len + UTF-8, or 1B null tag) + valueEnc.
 * valueEnc = 1B type tag + payload: NULL none; STRING 4B len + UTF-8 real bytes
 * (never {@code String.length()}); BOOLEAN 1B; INTEGER 4B; LONG 8B; DOUBLE 8B raw bits
 * (NaN/Infinity never rewritten through strings); BIGDECIMAL 4B scale + 4B len +
 * unscaledValue.toByteArray(); LOCAL_DATE 8B epochDay; LOCAL_DATE_TIME 16B; INSTANT 12B.
 * Accumulation stops growing once the byte limit is exceeded (clamped to limit+1);
 * the domain scan always continues over every value.
 *
 * <p>Fully synchronous and in-memory; no locks, threads, futures, background work or
 * external dependencies. Logging of values or full payloads does not exist here; no
 * Java serialization and no reflection over unknown classes. Cache orchestration
 * (R9 gates, coordination, storage) is explicitly out of scope for this class.
 */
public final class PreviewCacheValueCodec {

  /** Production defaults (design §5.4/§5.5): at most 200 rows and 1,000,000 budgeted bytes; <= boundary is storable. */
  public static final int DEFAULT_MAX_ROWS = 200;
  public static final long DEFAULT_MAX_BYTES = 1_000_000L;

  private PreviewCacheValueCodec() {}

  /** Outcome classification; design O1/O2/O3 as three explicit kinds. */
  public enum OutcomeKind {
    /** O1: in domain, within both limits, payload provided and storable. */
    STOREABLE,
    /** O2: in domain, a limit exceeded, complete payload still provided, share-only. */
    SHARE_ONLY,
    /** O3: out-of-domain value present, no payload provided at all. */
    NOT_SHAREABLE
  }

  /**
   * Storage limits. Only narrowing of the production defaults is accepted; a wider or
   * negative limit is rejected. Both bounds are inclusive ({@code <=} is storable).
   */
  public record Limits(int rowLimit, long byteLimit) {
    public Limits {
      if (rowLimit < 0 || rowLimit > DEFAULT_MAX_ROWS) {
        throw new IllegalArgumentException("行数上限只能在 0–" + DEFAULT_MAX_ROWS + " 内收窄");
      }
      if (byteLimit < 0 || byteLimit > DEFAULT_MAX_BYTES) {
        throw new IllegalArgumentException("字节上限只能在 0–" + DEFAULT_MAX_BYTES + " 内收窄");
      }
    }
  }

  /**
   * Immutable frozen payload. Construction is private on purpose: there is no public
   * entry point that bypasses the value-domain check and the defensive freeze; only the
   * codec itself can create instances. Read accessors expose unmodifiable structures.
   */
  public static final class Payload {
    private final List<Field> fields;
    private final List<Map<String, Object>> rows;
    private final boolean truncated;
    private final String completeness;
    private final long elapsedMs;

    private Payload(List<Field> fields, List<Map<String, Object>> rows,
        boolean truncated, String completeness, long elapsedMs) {
      this.fields = fields;
      this.rows = rows;
      this.truncated = truncated;
      this.completeness = completeness;
      this.elapsedMs = elapsedMs;
    }

    /** Unmodifiable field metadata list; Field records are immutable and shared. */
    public List<Field> fields() { return fields; }

    /** Unmodifiable row list; every row is an unmodifiable LinkedHashMap preserving key order and nulls. */
    public List<Map<String, Object>> rows() { return rows; }

    public boolean truncated() { return truncated; }

    public String completeness() { return completeness; }

    /** Leader-measured source-read elapsed time as-is; legal 0 is preserved, never recomputed. */
    public long elapsedMs() { return elapsedMs; }

    /**
     * Independent response projection: a new {@link ReadResult} with new fields/rows
     * lists and a new unmodifiable container for every row on every call, preserving
     * row order, key order and nulls. Only whitelist immutable scalars and immutable
     * Field records are shared by reference. Write attempts on the response are
     * rejected; one response never affects another response or the frozen snapshot.
     */
    public ReadResult toResponse() {
      List<Map<String, Object>> projectedRows = new ArrayList<>(rows.size());
      for (Map<String, Object> row : rows) {
        projectedRows.add(Collections.unmodifiableMap(new LinkedHashMap<>(row)));
      }
      return new ReadResult(
          Collections.unmodifiableList(new ArrayList<>(fields)),
          Collections.unmodifiableList(projectedRows),
          truncated, completeness, elapsedMs);
    }
  }

  /** Classification result: explicit outcome kind plus the payload (absent for O3). */
  public static final class Classification {
    private final OutcomeKind kind;
    private final Payload payload;

    private Classification(OutcomeKind kind, Payload payload) {
      this.kind = kind;
      this.payload = payload;
    }

    public OutcomeKind kind() { return kind; }

    /** Frozen payload for O1/O2; always null (absent) for O3 — never a shareable view of foreign values. */
    public Payload payload() { return payload; }

    /** True exactly for O1; O2 payloads are share-only, O3 provides nothing. */
    public boolean storageEligible() { return kind == OutcomeKind.STOREABLE; }
  }

  /** Freezes and classifies with the production default limits (200 rows / 1,000,000 bytes). */
  public static Classification freeze(ReadResult input) {
    return freeze(input, new Limits(DEFAULT_MAX_ROWS, DEFAULT_MAX_BYTES));
  }

  /**
   * Freezes and classifies with caller-provided (narrowing-only) limits. See the class
   * documentation for the exact value domain, freeze and byte-accounting contracts.
   */
  public static Classification freeze(ReadResult input, Limits limits) {
    if (input == null) throw new IllegalArgumentException("ReadResult 输入为 null，属于结构损坏");
    if (input.fields() == null) throw new IllegalArgumentException("fields 列表为 null，属于结构损坏");
    if (input.rows() == null) throw new IllegalArgumentException("rows 列表为 null，属于结构损坏");
    List<Field> frozenFields = freezeFields(input.fields());
    List<Map<String, Object>> frozenRows = new ArrayList<>(input.rows().size());
    long bytes = 1 + 4 + encodedFieldsSize(frozenFields) + 4; // truncated + fields count + fields + rows count
    boolean inDomain = true;
    for (Map<String, Object> row : input.rows()) {
      if (row == null) throw new IllegalArgumentException("行容器为 null，属于结构损坏");
      Map<String, Object> frozenRow = new LinkedHashMap<>(row);
      frozenRows.add(Collections.unmodifiableMap(frozenRow));
      if (inDomain) {
        long rowBytes = encodedRowSize(frozenRow);
        if (rowBytes < 0) {
          inDomain = false; // out-of-domain: keep freezing nothing further, drop the payload
        } else if (bytes <= limits.byteLimit()) {
          bytes = Math.min(limits.byteLimit() + 1, bytes + rowBytes);
        }
      }
    }
    if (!inDomain) return new Classification(OutcomeKind.NOT_SHAREABLE, null);
    bytes += sizeOfCompleteness(input.completeness()) + 8; // completeness + elapsedMs
    boolean storable = input.rows().size() <= limits.rowLimit() && bytes <= limits.byteLimit();
    Payload payload = new Payload(frozenFields, Collections.unmodifiableList(frozenRows),
        input.truncated(), input.completeness(), input.elapsedMs());
    return new Classification(storable ? OutcomeKind.STOREABLE : OutcomeKind.SHARE_ONLY, payload);
  }

  /** Copies the fields list and wraps it unmodifiable; null field entries are structural damage. */
  private static List<Field> freezeFields(List<Field> fields) {
    for (Field field : fields) {
      if (field == null) throw new IllegalArgumentException("fields 含 null 列元数据，属于结构损坏");
    }
    return Collections.unmodifiableList(new ArrayList<>(fields));
  }

  /** Completeness cost: 1B null tag, or 1B tag + 4B length + real UTF-8 byte length. */
  private static long sizeOfCompleteness(String completeness) {
    return completeness == null ? 1 : 1 + 4 + utf8Length(completeness);
  }

  /** Field metadata cost per the declared encoding; used only for the byte budget. */
  private static long encodedFieldsSize(List<Field> fields) {
    long total = 0;
    for (Field field : fields) {
      total += stringSize(field.name()) + 4 + stringSize(field.nativeType()) + 1;
    }
    return total;
  }

  /**
   * Encodes one already-frozen row: 4B entry count + key/value entries. Returns a
   * negative value as soon as any value is out of the whitelist domain; the caller then
   * settles on O3 and drops the payload. Row keys must be String (or null): any other
   * key type is structural damage, not a foreign value, because row keys are column
   * names by contract.
   */
  private static long encodedRowSize(Map<String, Object> row) {
    long total = 4;
    for (Map.Entry<?, ?> entry : row.entrySet()) { // wildcard: never compiler-cast a row key
      Object key = entry.getKey();
      if (key != null && key.getClass() != String.class) {
        throw new IllegalArgumentException("行键必须是 String 列名，属于结构损坏");
      }
      total += stringSize((String) key);
      long valueSize = encodedValueSize(entry.getValue());
      if (valueSize < 0) return -1;
      total += valueSize;
    }
    return total;
  }

  /**
   * Exact whitelist check and size in one pass. Returns the encoded size, or a
   * negative marker if the value is out of domain. Out-of-domain values are never
   * stringified, serialized, kept or logged; instanceof is exact per runtime class.
   */
  private static long encodedValueSize(Object value) {
    if (value == null) return 1;                     // 1B NULL tag
    Class<?> cls = value.getClass();
    if (cls == String.class) return 1 + 4 + utf8Length((String) value);
    if (cls == Boolean.class) return 1 + 1;
    if (cls == Integer.class) return 1 + 4;
    if (cls == Long.class) return 1 + 8;
    if (cls == Double.class) return 1 + 8;           // raw bits budget; NaN/Infinity untouched
    if (cls == BigDecimal.class) {
      BigDecimal decimal = (BigDecimal) value;
      return 1 + 4 + 4 + decimal.unscaledValue().toByteArray().length;
    }
    if (cls == LocalDate.class) return 1 + 8;
    if (cls == LocalDateTime.class) return 1 + 16;
    if (cls == Instant.class) return 1 + 12;
    return -1;                                       // out of domain: never shared, never stringified
  }

  /** String cost: 1B null tag, or 4B length prefix + real UTF-8 byte length. */
  private static long stringSize(String value) {
    return value == null ? 1 : 4 + utf8Length(value);
  }

  /** Real UTF-8 byte length (never String.length()); multi-byte characters counted faithfully. */
  private static long utf8Length(String value) {
    return value.getBytes(StandardCharsets.UTF_8).length;
  }
}
