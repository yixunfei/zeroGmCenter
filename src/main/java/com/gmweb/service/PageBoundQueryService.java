package com.gmweb.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.questions.PageQueryFilters;
import com.gmweb.questions.QuestionService;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/** Runs a saved query using only parameters declared by the current immutable page revision. */
@Service
public class PageBoundQueryService {
  private final PageReleaseService pages;
  private final QuestionService questions;
  private final AuthorizationService authorization;
  private final ObjectMapper mapper;

  public PageBoundQueryService(PageReleaseService pages, QuestionService questions, AuthorizationService authorization,
      ObjectMapper mapper) {
    this.pages = pages;
    this.questions = questions;
    this.authorization = authorization;
    this.mapper = mapper;
  }

  public ReadResult run(String route, long revision, String componentId, Map<String, Object> values, Authentication actor) {
    JsonNode component = component(route, revision, componentId, actor);
    JsonNode source = component.path("dataSource");
    Set<String> keys = filterKeys(source);
    if (keys.isEmpty() || !keys.equals(values.keySet()) || values.values().stream().anyMatch(value -> !scalar(value)))
      throw new IllegalArgumentException("请求参数与页面发布版本的查询绑定不匹配");
    Map<String, Object> parameters = new LinkedHashMap<>(values);
    source.path("queryFilters").fields().forEachRemaining(entry -> {
      var binding = entry.getValue();
      if ("static".equals(binding.path("source").asText()))
        parameters.put(entry.getKey(), mapper.convertValue(binding.get("value"), Object.class));
      if ("scope".equals(binding.path("source").asText())) {
        Long value = "gameId".equals(binding.path("key").asText())
            ? TenantContext.gameId() : TenantContext.environmentId();
        if (value == null) throw new IllegalArgumentException("请先选择页面查询所需的范围");
        parameters.put(entry.getKey(), value);
      }
    });
    ReadResult result = questions.run(source.path("id").longValue(), source.path("version").longValue(), parameters, actor.getName());
    component(route, revision, componentId, actor);
    Set<String> selected = new LinkedHashSet<>();
    component.path("columns").forEach(column -> selected.add(column.path("key").textValue()));
    return new ReadResult(result.fields().stream().filter(field -> selected.contains(field.name())).toList(),
        result.rows().stream().map(row -> project(row, selected)).toList(), result.truncated(), result.completeness(), result.elapsedMs());
  }

  private Map<String, Object> project(Map<String, Object> row, Set<String> selected) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (String key : selected) if (row.containsKey(key)) result.put(key, row.get(key));
    return result;
  }

  private JsonNode component(String route, long revision, String componentId, Authentication actor) {
    var page = pages.published(route);
    if (page.revision() == null || page.revision() != revision)
      throw new OperationConflictException("已发布页面版本已变更，请重新打开页面");
    JsonNode node;
    try { node = find(mapper.readTree(page.configJson()).path("components"), componentId, actor); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("已发布页面版本不可用"); }
    if (node == null || !"query".equals(node.path("dataSource").path("type").asText()))
      throw new IllegalArgumentException("页面查询组件不可用");
    return node;
  }

  private JsonNode find(JsonNode components, String id, Authentication actor) {
    for (JsonNode component : components) {
      JsonNode match = id.equals(component.path("id").asText()) ? component : find(component.path("children"), id, actor);
      if (match == null) continue;
      for (JsonNode permission : component.path("permissions")) authorization.require(actor, permission.textValue());
      return match;
    }
    return null;
  }

  static Set<String> filterKeys(JsonNode source) {
    JsonNode params = source.get("queryFilters");
    if (params == null) return Set.of();
    if (!params.isObject() || params.isEmpty() || params.size() > PageQueryFilters.MAX_BINDINGS)
      throw new IllegalArgumentException("页面查询参数配置无效");
    Set<String> keys = new LinkedHashSet<>();
    params.fields().forEachRemaining(entry -> {
      JsonNode binding = entry.getValue();
      JsonNode key = binding.path("key");
      boolean valid = switch (binding.path("source").asText()) {
        case "static" -> binding.has("value") && scalar(binding.get("value"));
        case "url" -> key.isTextual() && !key.asText().isBlank();
        case "scope" -> key.isTextual() && Set.of("gameId", "environmentId").contains(key.asText());
        case "input" -> true;
        case "output" -> key.isTextual() && !key.asText().isBlank()
            && binding.path("componentId").isTextual() && !binding.path("componentId").asText().isBlank();
        default -> false;
      };
      if (entry.getKey().isBlank() || !valid) throw new IllegalArgumentException("页面查询参数绑定无效（" + entry.getKey() + "）");
      keys.add(entry.getKey());
    });
    return keys;
  }

  private static boolean scalar(Object value) {
    if (value instanceof JsonNode node) return node.isNumber() || node.isBoolean() || (node.isTextual() && scalar(node.textValue()));
    return value instanceof Number || value instanceof Boolean || (value instanceof String text && !text.isEmpty() && text.length() <= 2000);
  }
}
