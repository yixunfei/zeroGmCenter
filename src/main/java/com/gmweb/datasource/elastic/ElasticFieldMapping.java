package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import java.util.*;

/** The source mapping, including the nested document chain for each predicate field. */
final class ElasticFieldMapping {
  private record MappedField(Field field, Property.Kind kind) {}

  private final Map<String, MappedField> fields = new LinkedHashMap<>();
  private final Set<String> conflicts = new HashSet<>();
  private final Map<String, Integer> mappedIndices = new HashMap<>();
  private final int indexCount;

  ElasticFieldMapping(GetMappingResponse response) {
    indexCount = response.result().size();
    response.result().values().forEach(mapping -> {
      Set<String> seen = new HashSet<>();
      collect(mapping.mappings().properties(), "", List.of(), 0, seen);
      seen.forEach(field -> mappedIndices.merge(field, 1, Integer::sum));
    });
    conflicts.forEach(fields::remove);
  }

  List<Field> fields() { return fields.values().stream().map(MappedField::field).toList(); }

  List<String> nestedPaths(String field) { return fields.get(field).field().nestedPaths(); }

  boolean mappedInEveryIndex(String field) { return mappedIndices.getOrDefault(field, 0) == indexCount; }

  private void collect(Map<String, Property> properties, String prefix, List<String> paths, int depth, Set<String> seen) {
    if (depth > 5) return;
    for (var entry : properties.entrySet()) {
      String name = prefix + entry.getKey();
      Property property = entry.getValue();
      ValueType type = valueType(property);
      if (paths.isEmpty() || type != ValueType.OBJECT)
        register(name, type, paths, property._kind(), seen);
      if (!paths.isEmpty() && property.isText()) {
        for (var subfield : property.text().fields().entrySet()) {
          if (subfield.getValue().isKeyword())
            register(name + "." + subfield.getKey(), ValueType.STRING, paths, subfield.getValue()._kind(), seen);
        }
      }
      if (property.isObject()) collect(property.object().properties(), name + ".", paths, depth + 1, seen);
      if (property.isNested()) {
        List<String> nested = new ArrayList<>(paths);
        nested.add(name);
        collect(property.nested().properties(), name + ".", List.copyOf(nested), depth + 1, seen);
      }
    }
  }

  private void register(String name, ValueType type, List<String> paths, Property.Kind kind, Set<String> seen) {
    MappedField field = new MappedField(new Field(name, type, null, true, !paths.isEmpty(), paths), kind);
    MappedField previous = fields.put(name, field);
    if (fields.size() > 1000) throw new IllegalArgumentException("索引字段超过 1000 项，请缩小索引范围");
    if (previous != null && (!previous.field().equals(field.field()) || (type == ValueType.OBJECT && previous.kind() != kind)))
      conflicts.add(name);
    seen.add(name);
  }

  private static ValueType valueType(Property property) {
    return switch (property._kind()) {
      case Long, Integer, Short, Byte, UnsignedLong -> ValueType.INTEGER;
      case Float, Double, HalfFloat, ScaledFloat -> ValueType.DECIMAL;
      case Boolean -> ValueType.BOOLEAN;
      case Date, DateNanos -> ValueType.DATETIME;
      case Object, Nested -> ValueType.OBJECT;
      case Text -> ValueType.UNKNOWN;
      default -> ValueType.STRING;
    };
  }
}
