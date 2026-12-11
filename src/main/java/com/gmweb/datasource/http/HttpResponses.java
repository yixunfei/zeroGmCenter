package com.gmweb.datasource.http;

import com.gmweb.datasource.DataContract.*;
import java.util.*;

/** Shared parsing and validation helpers for HTTP JSON sources. */
final class HttpResponses {
  private HttpResponses() {}

  static String validatedPath(String path) {
    return HttpResourcePaths.requireValidPath(path);
  }

  static Object applyNamespace(Object value, String namespace) {
    if (namespace == null || namespace.isBlank()) return value;
    for (String segment : namespace.split("\\."))
      value = value instanceof Map<?, ?> map ? map.get(segment) : null;
    return value;
  }

  /** Resolves a validated dot path against a JSON-like tree; null when any segment is missing. */
  static Object resolve(Object root, String dotPath) {
    Object value = root;
    for (String segment : dotPath.split("\\."))
      value = value instanceof Map<?, ?> map ? map.get(segment) : null;
    return value;
  }

  static List<Field> describe(List<Map<String, Object>> rows) {
    Map<String, ValueType> fields = new LinkedHashMap<>();
    rows.stream()
        .limit(100)
        .forEach(row -> row.forEach((key, value) -> fields.merge(key, type(value), (a, b) -> a == b ? a : ValueType.UNKNOWN)));
    return fields.entrySet().stream().map(entry -> new Field(entry.getKey(), entry.getValue(), true)).toList();
  }

  private static ValueType type(Object value) {
    if (value == null) return ValueType.UNKNOWN;
    if (value instanceof Boolean) return ValueType.BOOLEAN;
    if (value instanceof Integer || value instanceof Long) return ValueType.INTEGER;
    if (value instanceof Number) return ValueType.DECIMAL;
    if (value instanceof List<?>) return ValueType.ARRAY;
    if (value instanceof Map<?, ?>) return ValueType.OBJECT;
    return ValueType.STRING;
  }
}
