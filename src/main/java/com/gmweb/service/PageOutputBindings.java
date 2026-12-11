package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

final class PageOutputBindings {
  private PageOutputBindings() {}

  static void validate(JsonNode components, BiPredicate<JsonNode, String> arrayInput) {
    Map<String, JsonNode> byId = new LinkedHashMap<>();
    collect(components, byId);
    Set<String> visited = new HashSet<>();
    Set<String> visiting = new HashSet<>();
    byId.keySet().forEach(id -> visit(id, byId, visited, visiting, arrayInput));
  }

  private static void collect(JsonNode components, Map<String, JsonNode> byId) {
    for (JsonNode component : components) {
      byId.put(component.path("id").textValue(), component);
      collect(component.path("children"), byId);
    }
  }

  private static void visit(String id, Map<String, JsonNode> components, Set<String> visited, Set<String> visiting,
      BiPredicate<JsonNode, String> arrayInput) {
    if (visited.contains(id)) return;
    if (!visiting.add(id)) throw new IllegalArgumentException("组件参数包含循环依赖（" + id + "）");
    JsonNode component = components.get(id);
    JsonNode source = component.path("dataSource");
    JsonNode outputs = component.get("outputColumns");
    if (component.has("outputSelection") && (!"multiple".equals(component.path("outputSelection").textValue())
        || outputs == null)) throw invalidOutput(id);
    if (outputs != null) {
      Set<String> displayed = new HashSet<>();
      component.path("columns").forEach(column -> displayed.add(column.path("key").textValue()));
      Set<String> keys = new HashSet<>();
      if (!"table".equals(component.path("type").asText()) || !"query".equals(source.path("type").asText())
          || !outputs.isArray() || outputs.isEmpty()) throw invalidOutput(id);
      for (JsonNode key : outputs) {
        if (!key.isTextual() || !displayed.contains(key.textValue()) || !keys.add(key.textValue())) throw invalidOutput(id);
      }
    }
    boolean commandForm = "form".equals(component.path("type").asText()) && "command".equals(source.path("type").asText());
    JsonNode params = source.path("params");
    if (!commandForm) {
      for (JsonNode binding : params) {
        if ("output".equals(binding.path("source").asText()))
          throw new IllegalArgumentException("只有命令表单可将行输出作为操作参数（" + id + "）");
      }
    }
    for (JsonNode bindings : List.of(source.path("queryFilters"), params)) {
      for (var fields = bindings.fields(); fields.hasNext();) {
        var field = fields.next();
        JsonNode binding = field.getValue();
        if (!"output".equals(binding.path("source").asText())) continue;
        String producer = binding.path("componentId").textValue();
        String key = binding.path("key").textValue();
        JsonNode upstream = components.get(producer);
        if (upstream == null || key == null || !contains(upstream.path("outputColumns"), key))
          throw new IllegalArgumentException("组件参数引用了不可用的输出（" + id + "）");
        if ("multiple".equals(upstream.path("outputSelection").asText())
            && !(commandForm && bindings == params && arrayInput.test(source, field.getKey())))
          throw new IllegalArgumentException("多行选择需要绑定命令表单的数组参数（" + id + "）");
        visit(producer, components, visited, visiting, arrayInput);
      }
    }
    visiting.remove(id);
    visited.add(id);
  }

  private static boolean contains(JsonNode fields, String key) {
    for (JsonNode field : fields) if (key.equals(field.textValue())) return true;
    return false;
  }

  private static IllegalArgumentException invalidOutput(String id) {
    return new IllegalArgumentException("组件输出需要选择表格中显示的查询字段（" + id + "）");
  }
}
