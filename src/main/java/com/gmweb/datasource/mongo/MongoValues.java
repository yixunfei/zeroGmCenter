package com.gmweb.datasource.mongo;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import java.util.*;
import org.bson.*;
import org.bson.types.*;

final class MongoValues {
  private MongoValues() {}
  static ValueType type(Object value) {
    if (value == null) return ValueType.UNKNOWN;
    if (value instanceof Integer || value instanceof Long) return ValueType.INTEGER;
    if (value instanceof Number || value instanceof Decimal128) return ValueType.DECIMAL;
    if (value instanceof Boolean) return ValueType.BOOLEAN;
    if (value instanceof Date) return ValueType.DATETIME;
    if (value instanceof List<?>) return ValueType.ARRAY;
    if (value instanceof Map<?, ?>) return ValueType.OBJECT;
    return ValueType.STRING;
  }
  static void collect(Map<String, ValueType> fields, Document row, String prefix, int depth) {
    if (depth > 5 || fields.size() > 1000) return;
    row.forEach((key, value) -> {
      String name = prefix + key;
      if (key.startsWith("$") || key.contains(".")) return;
      ValueType current = type(value);
      if (value == null) fields.putIfAbsent(name, null);
      else fields.merge(name, current, (before, after) -> before == after ? before :
          Set.of(ValueType.INTEGER, ValueType.DECIMAL).contains(before) && Set.of(ValueType.INTEGER, ValueType.DECIMAL).contains(after)
              ? ValueType.DECIMAL : ValueType.UNKNOWN);
      if (value instanceof Document nested) collect(fields, nested, name + ".", depth + 1);
    });
  }
  static Object input(Field field, Object value) {
    Object normalized = QuerySafety.value(field, value);
    if (field.type() == ValueType.DATETIME) return Date.from(java.time.Instant.parse(normalized.toString()));
    if (normalized instanceof java.math.BigDecimal decimal) return new Decimal128(decimal);
    if (field.name().equals("_id") && normalized instanceof String text && ObjectId.isValid(text)) return new ObjectId(text);
    return normalized;
  }
  static Object output(Object value) {
    if (value instanceof ObjectId id) return id.toHexString();
    if (value instanceof Decimal128 decimal) return decimal.toString();
    if (value instanceof Binary binary) return Base64.getEncoder().encodeToString(binary.getData());
    if (value instanceof Document document) {
      Map<String, Object> result = new LinkedHashMap<>();
      document.forEach((key, item) -> result.put(key, output(item)));
      return result;
    }
    if (value instanceof List<?> list) return list.stream().map(MongoValues::output).toList();
    return ResultCollector.normalize(value);
  }
  static Object path(Document row, String path) {
    Object value = row;
    for (String segment : path.split("\\.")) value = value instanceof Map<?, ?> map ? map.get(segment) : null;
    return output(value);
  }
}
