package com.gmweb.datasource;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class ConditionGroupDeserializer extends StdDeserializer<ConditionGroup> {
  ConditionGroupDeserializer() { super(ConditionGroup.class); }

  @Override public ConditionGroup deserialize(JsonParser parser, DeserializationContext context) throws IOException {
    return group(parser, context, 1, new Budget());
  }

  private ConditionGroup group(JsonParser parser, DeserializationContext context, int depth, Budget budget) throws IOException {
    if (depth > ConditionGroup.MAX_DEPTH || ++budget.groups > ConditionGroup.MAX_FILTERS)
      return context.reportInputMismatch(ConditionGroup.class, "条件组超出层数或数量限制");
    if (!parser.isExpectedStartObjectToken())
      return context.reportInputMismatch(ConditionGroup.class, "条件组必须是对象");
    ConditionGroup.Logic logic = null;
    String scopeField = null;
    List<Filter> filters = new ArrayList<>();
    List<ConditionGroup> groups = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (JsonToken token = parser.nextToken(); token != JsonToken.END_OBJECT; token = parser.nextToken()) {
      if (token != JsonToken.FIELD_NAME || !seen.add(parser.currentName()))
        return context.reportInputMismatch(ConditionGroup.class, "条件组属性无效或重复");
      String field = parser.currentName();
      parser.nextToken();
      switch (field) {
        case "logic" -> {
          if (!parser.hasToken(JsonToken.VALUE_STRING))
            return context.reportInputMismatch(ConditionGroup.class, "请选择条件组的匹配方式");
          logic = context.readValue(parser, ConditionGroup.Logic.class);
        }
        case "filters" -> readFilters(parser, context, budget, filters);
        case "nestedScopeField" -> {
          if (!parser.hasToken(JsonToken.VALUE_STRING) || parser.getTextLength() > 100)
            return context.reportInputMismatch(ConditionGroup.class, "请选择同元素条件组的嵌套字段");
          scopeField = parser.getText();
        }
        case "groups" -> {
          requireArray(parser, context);
          while (parser.nextToken() != JsonToken.END_ARRAY) groups.add(group(parser, context, depth + 1, budget));
        }
        default -> { return context.reportInputMismatch(ConditionGroup.class, "条件组包含未知属性"); }
      }
    }
    try { return new ConditionGroup(logic, filters, groups, scopeField); }
    catch (IllegalArgumentException invalid) { return context.reportInputMismatch(ConditionGroup.class, invalid.getMessage()); }
  }

  private void readFilters(JsonParser parser, DeserializationContext context, Budget budget, List<Filter> filters) throws IOException {
    requireArray(parser, context);
    while (parser.nextToken() != JsonToken.END_ARRAY) {
      if (!parser.isExpectedStartObjectToken() || ++budget.filters > ConditionGroup.MAX_FILTERS)
        context.reportInputMismatch(ConditionGroup.class, "条件无效或超出数量限制");
      filters.add(readFilter(parser, context));
    }
  }

  private Filter readFilter(JsonParser parser, DeserializationContext context) throws IOException {
    String field = null;
    Operator operator = null;
    Object value = null;
    RelativeTime relativeTime = null;
    Set<String> seen = new HashSet<>();
    for (JsonToken token = parser.nextToken(); token != JsonToken.END_OBJECT; token = parser.nextToken()) {
      if (token != JsonToken.FIELD_NAME || !seen.add(parser.currentName()))
        return context.reportInputMismatch(ConditionGroup.class, "条件属性无效或重复");
      String key = parser.currentName();
      parser.nextToken();
      switch (key) {
        case "field" -> {
          if (!parser.hasToken(JsonToken.VALUE_STRING)) return context.reportInputMismatch(ConditionGroup.class, "请选择条件字段");
          field = parser.getText();
        }
        case "operator" -> {
          if (!parser.hasToken(JsonToken.VALUE_STRING)) return context.reportInputMismatch(ConditionGroup.class, "请选择条件操作符");
          operator = context.readValue(parser, Operator.class);
        }
        case "value" -> value = readValue(parser, context);
        case "relativeTime" -> {
          if (!parser.hasToken(JsonToken.VALUE_NULL)) relativeTime = context.readValue(parser, RelativeTime.class);
        }
        default -> { return context.reportInputMismatch(ConditionGroup.class, "条件包含未知属性"); }
      }
    }
    if (field == null || field.isBlank() || field.length() > 100 || operator == null)
      return context.reportInputMismatch(ConditionGroup.class, "条件字段或操作符无效");
    return new Filter(field, operator, value, Filter.Requirement.ANY, relativeTime, null);
  }

  private Object readValue(JsonParser parser, DeserializationContext context) throws IOException {
    if (!parser.isExpectedStartArrayToken()) return scalar(parser, context);
    List<Object> candidates = new ArrayList<>();
    while (parser.nextToken() != JsonToken.END_ARRAY) {
      if (candidates.size() == 100) return context.reportInputMismatch(ConditionGroup.class, "候选值最多 100 个");
      Object candidate = scalar(parser, context);
      if (candidate == null) return context.reportInputMismatch(ConditionGroup.class, "候选值不能为空");
      candidates.add(candidate);
    }
    return List.copyOf(candidates);
  }

  private Object scalar(JsonParser parser, DeserializationContext context) throws IOException {
    JsonToken token = parser.currentToken();
    if (token == null || !token.isScalarValue())
      return context.reportInputMismatch(ConditionGroup.class, "条件值必须为标量或候选列表");
    return switch (token) {
      case VALUE_STRING -> {
        if (parser.getTextLength() > 2000) yield context.reportInputMismatch(ConditionGroup.class, "条件值过长");
        yield parser.getText();
      }
      case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> parser.getDecimalValue();
      case VALUE_TRUE -> true;
      case VALUE_FALSE -> false;
      case VALUE_NULL -> null;
      default -> context.reportInputMismatch(ConditionGroup.class, "条件值无效");
    };
  }

  private void requireArray(JsonParser parser, DeserializationContext context) throws IOException {
    if (!parser.isExpectedStartArrayToken()) context.reportInputMismatch(ConditionGroup.class, "条件组成员必须是列表");
  }

  private static final class Budget {
    private int groups;
    private int filters;
  }
}
