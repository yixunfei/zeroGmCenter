package com.gmweb.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Canonical JSON tree used by legacy artifact facts and their codec.
 *
 * <p>This is the single owner of the canonical form, not a general serialization framework:
 *
 * <ul>
 *   <li>only JSON values are accepted: {@code null}, boolean, string, finite number, list, and
 *       object with string keys; POJOs, entities, arrays, enums and lazy references are rejected;
 *   <li>numbers are normalized to {@link BigDecimal} without trailing zeros, so {@code 1} and
 *       {@code 1.0} are the same value; exponents never appear in the canonical text;
 *   <li>object keys are written in {@link String#compareTo} (UTF-16 code unit) order, arrays keep
 *       their order;
 *   <li>strings must be well-formed UTF-16 (no unpaired surrogates) so the UTF-8 round trip cannot
 *       silently replace characters;
 *   <li>depth, node, text and total size limits are enforced before the recursion or the allocation
 *       that would exceed them.
 * </ul>
 *
 * <p>Frozen trees are unmodifiable and hold only immutable values. Shared sub-objects are copied
 * twice; only a container that is its own ancestor is a cycle.
 */
final class LegacyExportJson {
  /** Per input tree: one generation request or one hint tree. */
  static final int MAX_DEPTH = 16;

  static final int MAX_NODES = 10_000;
  static final int MAX_TEXT = 8_192;

  /**
   * Payload envelope limits. A tree may legally use all 16 levels and 10000 nodes; the payload
   * wraps each tree in the root and generation objects (two extra levels) and adds the fixed
   * schema, up to 500 columns and 500 four-field rules. The envelope budget is the schema maximum
   * plus two full trees, so every value accepted by {@code encode} is accepted by the parser
   * before {@code Generation} rechecks the per-tree limits.
   */
  static final int MAX_PAYLOAD_DEPTH = MAX_DEPTH + 2;

  /**
   * Root 1 + schemaVersion 1 + identity 7 + definition 8 + generation 2 + scope 7 + projection
   * 3005 (object 1 + columns 501 + planVersion 1 + rules 2501 + planSha256 1) + content 4.
   */
  static final int MAX_SCHEMA_NODES = 3_035;

  static final int MAX_PAYLOAD_NODES = MAX_SCHEMA_NODES + 2 * MAX_NODES;

  /** Canonical numbers stay short: identifiers, counts and limits, never wide decimals. */
  private static final int MAX_NUMBER_CHARS = 64;

  /**
   * A writer budget in characters. UTF-8 bytes are never fewer than characters, so this is a safe
   * lower bound that stops a runaway payload before the exact byte check in the codec.
   */
  private static final int MAX_WRITE_CHARS = LegacyExportArtifactFactsCodec.MAX_PAYLOAD_BYTES;

  private LegacyExportJson() {}

  static Map<String, Object> freezeObject(Object value, String field) {
    if (!(value instanceof Map<?, ?>)) throw fail(field + " must be a JSON object");
    Object frozen = freeze(value, 1, new int[] {0}, new IdentityHashMap<>(), field);
    return castObject(frozen, field);
  }

  private static Object freeze(
      Object value, int depth, int[] nodes, IdentityHashMap<Object, Boolean> path, String field) {
    if (depth > MAX_DEPTH) throw fail(field + " exceeds the JSON depth limit");
    if (++nodes[0] > MAX_NODES) throw fail(field + " exceeds the JSON node limit");
    if (value == null) return null;
    if (value instanceof String text) {
      requireText(text, field);
      return text;
    }
    if (value instanceof Boolean) return value;
    if (value instanceof Number number) return canonicalNumber(number, field);
    if (value instanceof Map<?, ?> map) {
      if (path.put(map, Boolean.TRUE) != null) throw fail(field + " contains a cycle");
      try {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          if (!(entry.getKey() instanceof String key)) throw fail(field + " has a non-string key");
          requireText(key, field);
          copy.put(key, freeze(entry.getValue(), depth + 1, nodes, path, field));
        }
        return Collections.unmodifiableMap(copy);
      } finally {
        path.remove(map);
      }
    }
    if (value instanceof List<?> list) {
      if (path.put(list, Boolean.TRUE) != null) throw fail(field + " contains a cycle");
      try {
        List<Object> copy = new ArrayList<>(Math.min(list.size(), 256));
        for (Object element : list) copy.add(freeze(element, depth + 1, nodes, path, field));
        return Collections.unmodifiableList(copy);
      } finally {
        path.remove(list);
      }
    }
    throw fail(field + " contains a value that is not JSON");
  }

  private static BigDecimal canonicalNumber(Number number, String field) {
    BigDecimal decimal;
    if (number instanceof BigDecimal value) {
      decimal = value;
    } else if (number instanceof BigInteger value) {
      decimal = new BigDecimal(value);
    } else if (number instanceof Double || number instanceof Float) {
      double asDouble = number.doubleValue();
      if (!Double.isFinite(asDouble)) throw fail(field + " contains a non-finite number");
      decimal = number instanceof Float ? new BigDecimal(number.toString()) : BigDecimal.valueOf(asDouble);
    } else if (number instanceof Byte
        || number instanceof Short
        || number instanceof Integer
        || number instanceof Long) {
      decimal = BigDecimal.valueOf(number.longValue());
    } else {
      throw fail(field + " contains an unsupported number");
    }
    if (decimal.signum() == 0) return BigDecimal.ZERO;
    // Stripping a positive scale only removes trailing zeros, so it cannot expand the value; the
    // dangerous integer expansion and text rendering both happen after the width check below.
    BigDecimal normalized = decimal.scale() > 0 ? decimal.stripTrailingZeros() : decimal;
    requireCanonicalWidth(normalized, field);
    if (normalized.scale() < 0) normalized = normalized.setScale(0);
    return normalized;
  }

  /**
   * Rejects a number whose canonical plain text would exceed {@link #MAX_NUMBER_CHARS} before any
   * operation that can allocate digits. Width is computed with {@code long} arithmetic from
   * precision, scale and sign, so extreme scales cannot overflow the check itself.
   */
  private static void requireCanonicalWidth(BigDecimal value, String field) {
    long precision = value.precision();
    long scale = value.scale();
    long width;
    if (scale <= 0) {
      // Integer form: precision digits followed by -scale zeros.
      width = precision - scale;
    } else if (precision > scale) {
      // "digits.digits": one decimal point.
      width = precision + 1;
    } else {
      // "0.000...digits": scale fractional places plus the leading "0.".
      width = scale + 2;
    }
    if (value.signum() < 0) width++;
    if (width > MAX_NUMBER_CHARS)
      throw fail(field + " contains a number above the canonical width");
  }

  static void requireText(String text, String field) {
    if (text.length() > MAX_TEXT) throw fail(field + " contains a string above the text limit");
    for (int i = 0; i < text.length(); i++) {
      char current = text.charAt(i);
      if (Character.isHighSurrogate(current)) {
        if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1)))
          throw fail(field + " contains an unpaired surrogate");
        i++;
      } else if (Character.isLowSurrogate(current)) {
        throw fail(field + " contains an unpaired surrogate");
      }
    }
  }

  /** Writes one canonical value; object keys are sorted, arrays keep their order. */
  static void write(StringBuilder out, Object value, int[] budget) {
    if (value == null) {
      raw(out, "null", budget);
    } else if (value instanceof String text) {
      writeString(out, text, budget);
    } else if (value instanceof Boolean flag) {
      raw(out, flag ? "true" : "false", budget);
    } else if (value instanceof BigDecimal number) {
      raw(out, number.toPlainString(), budget);
    } else if (value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long) {
      // Schema fields are written from their value type; integral numbers are already canonical.
      raw(out, value.toString(), budget);
    } else if (value instanceof Map<?, ?> map) {
      List<String> keys = new ArrayList<>(map.size());
      for (Object key : map.keySet()) keys.add((String) key);
      keys.sort(String::compareTo);
      raw(out, "{", budget);
      boolean first = true;
      for (String key : keys) {
        if (!first) raw(out, ",", budget);
        first = false;
        writeString(out, key, budget);
        raw(out, ":", budget);
        write(out, map.get(key), budget);
      }
      raw(out, "}", budget);
    } else if (value instanceof List<?> list) {
      raw(out, "[", budget);
      boolean first = true;
      for (Object element : list) {
        if (!first) raw(out, ",", budget);
        first = false;
        write(out, element, budget);
      }
      raw(out, "]", budget);
    } else {
      throw fail("value is not canonical JSON");
    }
  }

  /** Writes a canonical JSON string literal; rejects lone surrogates and over-long text. */
  static void writeString(StringBuilder out, String text, int[] budget) {
    requireText(text, "value");
    raw(out, "\"", budget);
    for (int i = 0; i < text.length(); i++) {
      char current = text.charAt(i);
      switch (current) {
        case '"' -> raw(out, "\\\"", budget);
        case '\\' -> raw(out, "\\\\", budget);
        case '\b' -> raw(out, "\\b", budget);
        case '\f' -> raw(out, "\\f", budget);
        case '\n' -> raw(out, "\\n", budget);
        case '\r' -> raw(out, "\\r", budget);
        case '\t' -> raw(out, "\\t", budget);
        default -> {
          if (current < 0x20)
            raw(out, String.format(java.util.Locale.ROOT, "\\u%04x", (int) current), budget);
          else raw(out, String.valueOf(current), budget);
        }
      }
    }
    raw(out, "\"", budget);
  }

  static void raw(StringBuilder out, String text, int[] budget) {
    budget[0] += text.length();
    if (budget[0] > MAX_WRITE_CHARS) throw fail("payload exceeds the size limit");
    out.append(text);
  }

  /** Parses one JSON object, rejecting duplicate keys, trailing content and any over-limit input. */
  static Map<String, Object> parse(byte[] payload) {
    JsonFactory factory =
        JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    try (JsonParser parser = factory.createParser(payload)) {
      if (parser.nextToken() != JsonToken.START_OBJECT)
        throw fail("payload must be a JSON object");
      Object value = read(parser, 1, new int[] {0});
      if (parser.nextToken() != null) throw fail("payload has trailing content");
      return castObject(value, "payload");
    } catch (IOException e) {
      // Never attach the parser exception: its message can quote payload bytes.
      throw fail("payload is not valid JSON");
    }
  }

  private static Object read(JsonParser parser, int depth, int[] nodes) throws IOException {
    if (depth > MAX_PAYLOAD_DEPTH) throw fail("payload exceeds the JSON depth limit");
    if (++nodes[0] > MAX_PAYLOAD_NODES) throw fail("payload exceeds the JSON node limit");
    JsonToken token = parser.currentToken();
    if (token == null) throw fail("payload is truncated");
    switch (token) {
      case START_OBJECT:
        {
          Map<String, Object> object = new LinkedHashMap<>();
          while (parser.nextToken() != JsonToken.END_OBJECT) {
            String name = parser.currentName();
            requireText(name, "payload");
            parser.nextToken();
            object.put(name, read(parser, depth + 1, nodes));
          }
          return Collections.unmodifiableMap(object);
        }
      case START_ARRAY:
        {
          List<Object> list = new ArrayList<>();
          while (parser.nextToken() != JsonToken.END_ARRAY) list.add(read(parser, depth + 1, nodes));
          return Collections.unmodifiableList(list);
        }
      case VALUE_STRING:
        {
          String text = parser.getText();
          requireText(text, "payload");
          return text;
        }
      case VALUE_NUMBER_INT:
      case VALUE_NUMBER_FLOAT:
        return canonicalNumber(parser.getDecimalValue(), "payload");
      case VALUE_TRUE:
        return Boolean.TRUE;
      case VALUE_FALSE:
        return Boolean.FALSE;
      case VALUE_NULL:
        return null;
      default:
        throw fail("payload is not valid JSON");
    }
  }

  private static Map<String, Object> castObject(Object value, String field) {
    if (!(value instanceof Map<?, ?> map)) throw fail(field + " must be a JSON object");
    @SuppressWarnings("unchecked")
    Map<String, Object> object = (Map<String, Object>) map;
    return object;
  }

  private static LegacyExportArtifactFactsException fail(String reason) {
    return new LegacyExportArtifactFactsException(reason);
  }
}
