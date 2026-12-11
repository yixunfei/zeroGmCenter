package com.gmweb.routing.cache;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.routing.DatasetQueryPlanner.Prepared;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * H07-PREVIEW-CACHE-KEY: deterministic canonical cache keys for the bounded in-process
 * preview cache (design H07-PREVIEW-CACHE-DESIGN-r9 §3). Pure, synchronous and in-memory:
 * no policy service, database, prepare, context static read, store, waiter, TTL, thread,
 * logging or persistence. No user-visible behavior changes; the cache itself stays disabled.
 *
 * <p>Inputs are explicit only; the factory is not an authorization gate and never re-decides
 * policy. Real provenance of every parameter (R9 §3.1): {@code tenant} comes from
 * {@code TenantContext.require()} and {@code subject} from {@code authentication.getName()}
 * after the future caller has proven the three-way subject consistency (§1.5);
 * {@code stamp} is {@code plan.summary().stamp()} (DatasetQueryPlanner.prepare:48);
 * {@code request} is the validated preview request (context taken from
 * {@code request.context()}, the same object the planner exposes); {@code dataset} is
 * {@code plan.dataset()} providing datasetId and field metadata; {@code snapshot} is the
 * policy evidence captured once by the future caller, contributing only its
 * {@link PreviewCachePolicySnapshot#fingerprint() fingerprint}. Preparing, field
 * authorization and aggregation exclusion belong to the caller; this module only rejects
 * missing required structure so that no incomplete key is ever produced.
 *
 * <p>Canonical encoding, format version 1 — a single byte stream in this fixed order, then
 * SHA-256, lowercase 64-digit hex. Scoped bindings use format version 2 and append the
 * resolved physical scope predicates in binding order, including the exact text values:
 * <ol>
 *   <li>format version byte {@code 0x01};</li>
 *   <li>{@code tenant} (LONG), {@code subject} (STRING), {@code datasetId} (LONG);</li>
 *   <li>complete ExecutionStamp: datasetId, routeId, bindingId, connectionId (LONG each),
 *       then version count (int32) and every entry — key STRING + value LONG — sorted by
 *       key in Java String natural order (UTF-16 code units, matching the snapshot
 *       fingerprint); no version entry may be dropped and null keys/values are rejected;</li>
 *   <li>Context in exact field order: environmentId (LONG or NULL), regionKey (STRING),
 *       channelKey (STRING), zoneId (LONG or NULL) — null allowed for all four, and null
 *       and empty stay distinct for the two strings;</li>
 *   <li>query shape: fields (int32 count + STRING each, request order), filters (int32
 *       count, every duplicate kept, each item fully encoded then items sorted), sort
 *       (int32 count + STRING field + BOOLEAN descending each, request order), limit
 *       (INT tag + int32);</li>
 *   <li>policy snapshot fingerprint (STRING, non-null, key material only — never a
 *       substitute for the future sameAs recheck);</li>
 *   <li>result schema: int32 count + every dataset field in order — STRING name + STRING
 *       ValueType name (the complete dataset.fields list, not request.fields;
 *       nativeType/nullable deliberately not part of the key per R9).</li>
 * </ol>
 *
 * <p>Type tags: {@code 0x00} NULL; {@code 0x01} STRING = int32 UTF-8 byte length + bytes
 * (real UTF-8 length, never {@code String.length()}); {@code 0x02} BOOLEAN = 1 byte;
 * {@code 0x03} LONG = 8 bytes big-endian two's complement; {@code 0x04} DECIMAL = int32
 * scale + int32 length + {@code unscaledValue().toByteArray()} (scale is kept exactly as
 * returned by {@link QuerySafety#value}, never stripped, and no double conversion ever
 * happens); {@code 0x05} INT = 4 bytes big-endian (limit). Collection counts and the
 * DECIMAL scale/length are plain int32 big-endian. Enum components (operator, ValueType)
 * are encoded as their {@code name()} string, never ordinal. The length prefixes make
 * {@code ["ab","c"]} and {@code ["a","bc"]} distinct, and NULL is distinct from empty.
 *
 * <p>Filters are a duplicate-preserving multiset: each filter is first fully encoded as
 * (STRING field, STRING operator name, typed value), where the field metadata is looked up
 * with {@link QuerySafety#field} (unknown fields propagate its IllegalArgumentException) and
 * the typed value comes from an explicit {@link QuerySafety#value} call whose conversion
 * failures propagate unchanged — never a raw value, a default key or a swallowed error.
 * {@code IN} requires a legal non-empty List of at most 100 items, encoded item by item in
 * request order (never sorted, never de-duplicated). {@code IS_NULL}/{@code NOT_NULL} ignore
 * the original value entirely: it is never read, stringified or passed to
 * {@code QuerySafety.value}; the encoded value is the single NULL tag. The items are then
 * ordered by signed byte lexicographic comparison of their complete encodings
 * ({@code Arrays.compare(byte[], byte[])}: bytes are compared as signed values — a
 * deterministic total order; the design requires stable ordering, not unsigned semantics),
 * a stable sort that keeps every duplicate;
 * input filter order never matters, so {@code [x>1]} and {@code [x>1, x>1]} differ while
 * reordered multisets share one key.
 *
 * <p>Every string component travels through the single {@link Writer#writeString} encoding
 * path, which is strictly lossless: unpaired UTF-16 surrogate characters (a lone high or
 * low surrogate) are rejected with {@link IllegalArgumentException} by a UTF-8
 * {@link java.nio.charset.CharsetEncoder} configured with {@link CodingErrorAction#REPORT}
 * — never replaced, dropped, truncated or rewritten to {@code '?'}, and no default key is
 * produced; the rejection message carries no string content. Valid surrogate pairs, CJK,
 * Latin-1 supplements, ASCII, the literal {@code '?'}, empty strings and legal nulls keep
 * their documented encoding, and values ignored by {@code IS_NULL}/{@code NOT_NULL} are
 * still never read, so malformed characters in an ignored value are not newly rejected.
 *
 * <p>Instances are immutable and safe for future map lookups: {@link #equals},
 * {@link #hashCode} and {@link #id()} are based only on the key id (the digest). Neither
 * the key nor any auxiliary structure retains tenant/subject/request values, filter
 * values, mutable lists, the policy evidence or the canonical bytes; nothing is logged,
 * persisted or exposed in responses. Mutating any input after this call returns never
 * changes an already generated key. The only constructor is private, so no externally
 * forged id can enter the system; default printing exposes the digest only.
 */
public final class PreviewCacheKey {

  private static final byte FORMAT_VERSION = 1;
  private static final byte SCOPED_FORMAT_VERSION = 2;
  private static final byte GROUPED_FORMAT_VERSION = 3;
  private static final byte TAG_NULL = 0x00;
  private static final byte TAG_STRING = 0x01;
  private static final byte TAG_BOOLEAN = 0x02;
  private static final byte TAG_LONG = 0x03;
  private static final byte TAG_DECIMAL = 0x04;
  private static final byte TAG_INT = 0x05;

  private final String id;

  private PreviewCacheKey(String id) { this.id = Objects.requireNonNull(id, "key id is required"); }

  /** Lowercase 64-digit hex SHA-256 of the canonical bytes; safe for maps, logs and storage. */
  public String id() { return id; }

  @Override
  public boolean equals(Object other) {
    return other instanceof PreviewCacheKey key && id.equals(key.id);
  }

  @Override
  public int hashCode() { return id.hashCode(); }

  /** Digest only; tenant, subject, filter values and canonical bytes are never printed. */
  @Override
  public String toString() { return "PreviewCacheKey[id=" + id + "]"; }

  /**
   * Builds the canonical key from explicit inputs. Required structure that is missing is
   * rejected with NullPointerException/IllegalArgumentException; conversion failures of
   * {@link QuerySafety#value} and unknown filter fields propagate unchanged. No default
   * key and no partial key is ever produced.
   */
  public static PreviewCacheKey canonical(long tenant, String subject, ExecutionStamp stamp,
      PreviewRequest request, DatasetView dataset, PreviewCachePolicySnapshot snapshot) {
    return canonical(tenant, subject, stamp, request, dataset, snapshot, List.of());
  }

  static PreviewCacheKey canonical(long tenant, String subject, Prepared plan,
      PreviewRequest request, PreviewCachePolicySnapshot snapshot) {
    return canonical(tenant, subject, plan.summary().stamp(), request, plan.dataset(), snapshot,
        plan.resolvedScope());
  }

  private static PreviewCacheKey canonical(long tenant, String subject, ExecutionStamp stamp,
      PreviewRequest request, DatasetView dataset, PreviewCachePolicySnapshot snapshot,
      List<Filter> scope) {
    Objects.requireNonNull(subject, "subject is required");
    Objects.requireNonNull(stamp, "execution stamp is required");
    Objects.requireNonNull(request, "preview request is required");
    Objects.requireNonNull(dataset, "dataset view is required");
    Objects.requireNonNull(snapshot, "policy snapshot is required");
    Objects.requireNonNull(request.context(), "request context is required");
    if (request.aggregation() != null) {
      throw new IllegalArgumentException("Aggregation requests are excluded from preview cache keys");
    }
    if (stamp.datasetId() != dataset.id()) {
      throw new IllegalArgumentException("Execution stamp datasetId does not match the dataset view");
    }
    List<Field> metadata = requireMetadata(dataset.fields());
    requireStampVersions(stamp.versions());
    Writer writer = new Writer();
    writer.writeByte(request.filterGroup() != null ? GROUPED_FORMAT_VERSION
        : scope.isEmpty() ? FORMAT_VERSION : SCOPED_FORMAT_VERSION);
    writer.writeLong(tenant);
    writer.writeString(subject);
    writer.writeLong(dataset.id());
    appendStamp(writer, stamp);
    appendContext(writer, request.context());
    appendQueryShape(writer, request, metadata);
    if (request.filterGroup() != null) appendGroup(writer, request.filterGroup(), metadata);
    writer.writeString(Objects.requireNonNull(snapshot.fingerprint(), "snapshot fingerprint is required"));
    appendSchema(writer, metadata);
    if (!scope.isEmpty() || request.filterGroup() != null) {
      writer.writeCount(scope.size());
      for (Filter predicate : scope) {
        writer.writeString(predicate.field());
        writer.writeString((String) predicate.value());
      }
    }
    return new PreviewCacheKey(writer.digest());
  }

  private static void appendGroup(Writer writer, com.gmweb.datasource.ConditionGroup group, List<Field> metadata) {
    writer.writeString(group.logic().name());
    if (group.logic().nested()) writer.writeString(group.nestedScopeField());
    appendFilters(writer, group.filters(), metadata);
    writer.writeCount(group.groups().size());
    for (var child : group.groups()) appendGroup(writer, child, metadata);
  }

  /** Stamp: four ids plus every version entry, expanded in key-sorted order. */
  private static void appendStamp(Writer writer, ExecutionStamp stamp) {
    writer.writeLong(stamp.datasetId());
    writer.writeLong(stamp.routeId());
    writer.writeLong(stamp.bindingId());
    writer.writeLong(stamp.connectionId());
    Map<String, Long> versions = stamp.versions();
    writer.writeCount(versions.size());
    for (Map.Entry<String, Long> entry : new TreeMap<>(versions).entrySet()) {
      writer.writeString(entry.getKey());
      writer.writeLong(entry.getValue());
    }
  }

  /** Context: the two nullable ids and the two nullable keys; null and empty stay distinct. */
  private static void appendContext(Writer writer, Context context) {
    writeNullableLong(writer, context.environmentId());
    writer.writeString(context.regionKey());
    writer.writeString(context.channelKey());
    writeNullableLong(writer, context.zoneId());
  }

  private static void writeNullableLong(Writer writer, Long value) {
    if (value == null) writer.writeByte(TAG_NULL); else writer.writeLong(value);
  }

  /** Query shape: ordered fields, multiset filters, ordered sort and typed limit. */
  private static void appendQueryShape(Writer writer, PreviewRequest request, List<Field> metadata) {
    List<String> fields = Objects.requireNonNull(request.fields(), "request fields are required");
    writer.writeCount(fields.size());
    for (String field : fields) {
      Objects.requireNonNull(field, "requested field name is required");
      writer.writeString(field);
    }
    appendFilters(writer, request.filters(), metadata);
    appendSort(writer, request.sort());
    writer.writeInt(request.limit());
  }

  /** Encodes every filter first, then writes count + sorted encodings; duplicates survive. */
  private static void appendFilters(Writer writer, List<Filter> filters, List<Field> metadata) {
    Objects.requireNonNull(filters, "request filters are required");
    List<byte[]> encoded = new ArrayList<>(filters.size());
    for (Filter filter : filters) {
      Objects.requireNonNull(filter, "filter is required");
      encoded.add(encodeFilter(filter, metadata));
    }
    encoded.sort(Arrays::compare);
    writer.writeCount(encoded.size());
    for (byte[] item : encoded) writer.writeBytes(item);
  }

  /** One complete filter encoding: field, operator name and typed value. */
  private static byte[] encodeFilter(Filter filter, List<Field> metadata) {
    Objects.requireNonNull(filter.field(), "filter field is required");
    Objects.requireNonNull(filter.operator(), "filter operator is required");
    Field field = QuerySafety.field(metadata, filter.field());
    Writer item = new Writer();
    item.writeString(filter.field());
    item.writeString(filter.operator().name());
    appendFilterValue(item, field, filter);
    return item.bytes();
  }

  /** IS_NULL/NOT_NULL ignore the original value (never read, never stringified); IN keeps order. */
  private static void appendFilterValue(Writer item, Field field, Filter filter) {
    if (filter.operator() == Operator.IS_NULL || filter.operator() == Operator.NOT_NULL) {
      item.writeByte(TAG_NULL);
      return;
    }
    if (filter.operator() == Operator.IN) {
      if (!(filter.value() instanceof List<?> items) || items.isEmpty() || items.size() > 100) {
        throw new IllegalArgumentException("IN 候选值应为 1–100 个值");
      }
      item.writeCount(items.size());
      for (Object candidate : items) appendTypedValue(item, field, candidate);
      return;
    }
    appendTypedValue(item, field, filter.value());
  }

  /** Explicit real conversion; the canonical value class decides the tag, never the raw JSON type. */
  private static void appendTypedValue(Writer item, Field field, Object input) {
    Object typed = QuerySafety.value(field, input);
    if (typed instanceof Long value) item.writeLong(value);
    else if (typed instanceof BigDecimal value) item.writeDecimal(value);
    else if (typed instanceof Boolean value) item.writeBoolean(value);
    else if (typed instanceof String value) item.writeString(value);
    else throw new IllegalStateException("QuerySafety 返回了意外的规范值类型");
  }

  /** Sort: request order, real boolean direction per item. */
  private static void appendSort(Writer writer, List<Sort> sort) {
    Objects.requireNonNull(sort, "request sort is required");
    writer.writeCount(sort.size());
    for (Sort item : sort) {
      Objects.requireNonNull(item, "sort item is required");
      Objects.requireNonNull(item.field(), "sort field is required");
      writer.writeString(item.field());
      writer.writeBoolean(item.descending());
    }
  }

  /** Result schema: every dataset field in order with its ValueType name. */
  private static void appendSchema(Writer writer, List<Field> metadata) {
    writer.writeCount(metadata.size());
    for (Field field : metadata) {
      writer.writeString(field.name());
      writer.writeString(field.type().name());
    }
  }

  private static List<Field> requireMetadata(List<Field> fields) {
    Objects.requireNonNull(fields, "dataset fields are required");
    for (Field field : fields) {
      Objects.requireNonNull(field, "dataset field is required");
      Objects.requireNonNull(field.name(), "dataset field name is required");
      Objects.requireNonNull(field.type(), "dataset field type is required");
    }
    return fields;
  }

  private static void requireStampVersions(Map<String, Long> versions) {
    Objects.requireNonNull(versions, "stamp versions are required");
    for (Map.Entry<String, Long> entry : versions.entrySet()) {
      Objects.requireNonNull(entry.getKey(), "version key is required");
      Objects.requireNonNull(entry.getValue(), "version value is required");
    }
  }

  /**
   * Single-use byte sink for one key construction; never retained beyond the call and
   * never exposed. Encoding mirrors the class documentation exactly.
   */
  private static final class Writer {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    void writeByte(int value) { out.write(value); }

    void writeBytes(byte[] bytes) { out.write(bytes, 0, bytes.length); }

    /** Collection count: plain int32 big-endian. */
    void writeCount(int value) {
      writeRawInt(value);
    }

    /** Typed int (limit): INT tag + int32 big-endian. */
    void writeInt(int value) {
      writeByte(TAG_INT);
      writeRawInt(value);
    }

    /** Typed long: LONG tag + 8 bytes big-endian. */
    void writeLong(long value) {
      writeByte(TAG_LONG);
      for (int shift = 56; shift >= 0; shift -= 8) out.write((int) ((value >>> shift) & 0xFF));
    }

    void writeBoolean(boolean value) {
      writeByte(TAG_BOOLEAN);
      writeByte(value ? 1 : 0);
    }

    /**
     * NULL tag, or STRING tag + int32 real UTF-8 byte length + strictly encoded bytes.
     * Every string component of the key (subject, stamp version keys, context keys, field
     * and sort names, filter values, IN items, schema names, fingerprint) funnels through
     * here, so this is the one shared lossless-encoding gate.
     */
    void writeString(String value) {
      if (value == null) {
        writeByte(TAG_NULL);
        return;
      }
      byte[] bytes = strictUtf8Bytes(value);
      writeByte(TAG_STRING);
      writeRawInt(bytes.length);
      writeBytes(bytes);
    }

    /**
     * Lossless UTF-8 encoding: malformed UTF-16 (an unpaired high or low surrogate) is
     * reported as a coding error and surfaced as IllegalArgumentException, never silently
     * replaced with '?' by the default encoder. Valid strings produce exactly the bytes of
     * {@code String.getBytes(StandardCharsets.UTF_8)}, so the canonical format is unchanged.
     * The message carries no string content, so subject or filter plaintext cannot leak.
     */
    private static byte[] strictUtf8Bytes(String value) {
      try {
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(value));
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return bytes;
      } catch (CharacterCodingException rejected) {
        throw new IllegalArgumentException(
            "键字符串包含未配对的 UTF-16 代理字符，无法无损编码为 UTF-8");
      }
    }

    /** DECIMAL tag + int32 scale + int32 length + two's complement big-endian unscaled value. */
    void writeDecimal(BigDecimal value) {
      byte[] unscaled = value.unscaledValue().toByteArray();
      writeByte(TAG_DECIMAL);
      writeRawInt(value.scale());
      writeRawInt(unscaled.length);
      writeBytes(unscaled);
    }

    private void writeRawInt(int value) {
      out.write((value >>> 24) & 0xFF);
      out.write((value >>> 16) & 0xFF);
      out.write((value >>> 8) & 0xFF);
      out.write(value & 0xFF);
    }

    byte[] bytes() { return out.toByteArray(); }

    String digest() {
      MessageDigest digest;
      try {
        digest = MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException impossible) {
        throw new IllegalStateException("SHA-256 is unavailable", impossible);
      }
      return HexFormat.of().formatHex(digest.digest(bytes()));
    }
  }
}
