package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class PageAssetInputs {
  private PageAssetInputs() {}

  static void validate(JsonNode schema) {
    JsonNode inputs = schema.get("assetInputs");
    if (inputs == null) return;
    if (!inputs.isArray() || inputs.size() > 10) throw new IllegalArgumentException("模板最多支持 10 个输入");
    Map<String, JsonNode> components = new HashMap<>();
    collect(schema.path("components"), components);
    Set<Target> targets = new HashSet<>();
    for (JsonNode input : inputs) {
      var target = new Target(input.path("componentId").textValue(), input.path("field").textValue());
      JsonNode label = input.path("label");
      JsonNode component = components.get(target.componentId());
      JsonNode source = component == null ? null : component.path("dataSource");
      if (target.field() == null || source == null || !"query".equals(source.path("type").asText())
          || !"static".equals(source.path("queryFilters").path(target.field()).path("source").asText())
          || !label.isTextual() || label.textValue().isBlank() || label.textValue().length() > 200 || !targets.add(target))
        throw new IllegalArgumentException("模板输入需要绑定不同的固定查询参数");
    }
  }

  private static void collect(JsonNode children, Map<String, JsonNode> components) {
    for (JsonNode component : children) {
      components.put(component.path("id").textValue(), component);
      collect(component.path("children"), components);
    }
  }

  private record Target(String componentId, String field) {}
}
