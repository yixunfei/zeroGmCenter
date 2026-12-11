package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.*;
import java.math.BigDecimal;
import java.util.*;

public final class QuerySafety {
  private QuerySafety() {}

  public static void validate(ReadRequest request, List<Field> metadata) {
    if (request == null || request.limit() < 1 || request.limit() > 200
        || request.fields() == null || request.fields().isEmpty() || request.fields().size() > 100
        || request.filters() == null
        || request.sort() == null || request.sort().size() > 5)
      throw new IllegalArgumentException("预览请求超出字段、条件或行数限制");
    List<Filter> leaves = request.filterGroup() == null ? List.of() : request.filterGroup().leaves();
    if (request.filters().size() + leaves.size() > ConditionGroup.MAX_FILTERS)
      throw new IllegalArgumentException("筛选条件与强制范围合计不能超过 30 项");
    Map<String, Field> fields = new HashMap<>();
    metadata.forEach(field -> fields.put(field.name(), field));
    if (new HashSet<>(request.fields()).size() != request.fields().size())
      throw new IllegalArgumentException("查询字段不能重复");
    request.fields().forEach(name -> requireProjectable(require(fields, name)));
    request.sort().forEach(sort -> scalar(requireProjectable(require(fields, sort.field()))));
    for (Filter filter : request.filters()) {
      if (filter == null) throw new IllegalArgumentException("筛选条件不能为空");
      validateFilter(filter, require(fields, filter.field()));
    }
    if (request.filterGroup() != null) validateGroup(request.filterGroup(), fields, false);
  }

  private static void validateGroup(ConditionGroup group, Map<String, Field> fields, boolean nestedScope) {
    if (group.logic().nested()) {
      Field anchor = require(fields, group.nestedScopeField());
      if (!anchor.filterOnly()) throw new IllegalArgumentException("同元素条件组需要选择嵌套数组字段");
    }
    boolean insideNested = nestedScope || group.logic().nested();
    for (Filter filter : group.filters()) {
      Field field = require(fields, filter.field());
      if (insideNested != field.filterOnly())
        throw new IllegalArgumentException(insideNested ? "同元素条件组仅支持嵌套数组字段" : "请在同元素条件组中选择嵌套数组字段");
      validateFilter(filter, field);
    }
    for (ConditionGroup child : group.groups()) validateGroup(child, fields, insideNested);
  }

  private static void validateFilter(Filter filter, Field field) {
    scalar(field);
    switch (filter.requirement()) {
      case ROOT, ENFORCED_ROOT -> {
        if (field.filterOnly()) throw new IllegalArgumentException("范围或普通筛选字段已变为嵌套字段，请检查数据映射");
      }
      case FILTER_ONLY -> {
        if (!field.filterOnly()) throw new IllegalArgumentException("来源字段已不再是嵌套筛选字段，请检查数据映射");
      }
      case ANY -> { }
    }
    if (filter.operator() == null) throw new IllegalArgumentException("请选择条件操作符");
    if (filter.usesRelativeTime()) {
      validateRelativeTime(filter, field);
      return;
    }
    if (filter.relativeTime() != null) throw new IllegalArgumentException("当前操作符不支持相对时间配置");
    if (filter.operator() == Operator.IS_NULL || filter.operator() == Operator.NOT_NULL) return;
    if (filter.operator() == Operator.IN) {
      if (!(filter.value() instanceof List<?> list) || list.isEmpty() || list.size() > 100)
        throw new IllegalArgumentException("候选值应为 1–100 个值");
      list.forEach(value -> value(field, value));
    } else value(field, filter.value());
    if (field.type() == ValueType.BOOLEAN && !Set.of(Operator.EQ, Operator.NE, Operator.IN).contains(filter.operator()))
      throw new IllegalArgumentException("布尔字段仅支持等于、不等于或候选值比较");
  }

  public static void validateRelativeTime(Filter filter, Field field) {
    if (field.type() != ValueType.DATETIME || filter.relativeTime() == null || filter.value() != null)
      throw new IllegalArgumentException("相对时间仅支持日期时间字段，请提供相对时间配置");
  }

  public static Object value(Field field, Object input) {
    if (input == null) throw new IllegalArgumentException("请使用为空/不为空条件判断空值");
    if (!(input instanceof String || input instanceof Number || input instanceof Boolean))
      throw new IllegalArgumentException("条件值必须为标量");
    String text = String.valueOf(input);
    if (text.length() > 2000) throw new IllegalArgumentException("条件值过长");
    try {
      return switch (field.type()) {
        case INTEGER -> new BigDecimal(text).longValueExact();
        case DECIMAL -> new BigDecimal(text);
        case BOOLEAN -> {
          if (!Set.of("true", "false").contains(text.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException();
          yield Boolean.parseBoolean(text);
        }
        case DATE -> java.time.LocalDate.parse(text).toString();
        case DATETIME -> java.time.Instant.parse(text).toString();
        default -> text;
      };
    } catch (Exception e) { throw new IllegalArgumentException("字段 " + field.name() + " 的条件值与类型不匹配"); }
  }

  public static Field field(List<Field> metadata, String name) {
    return metadata.stream().filter(item -> item.name().equals(name)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("字段不存在: " + name));
  }

  public static Field requireProjectable(Field field) {
    if (field.filterOnly()) throw new IllegalArgumentException("字段 " + field.name() + " 仅支持嵌套筛选");
    return field;
  }

  private static Field require(Map<String, Field> fields, String name) {
    Field field = fields.get(name);
    if (field == null) throw new IllegalArgumentException("字段不在当前数据对象中: " + name);
    return field;
  }

  private static void scalar(Field field) {
    if (Set.of(ValueType.ARRAY, ValueType.OBJECT, ValueType.UNKNOWN).contains(field.type()))
      throw new IllegalArgumentException("字段 " + field.name() + " 暂不支持此条件或排序，请选择标量字段");
  }
}
