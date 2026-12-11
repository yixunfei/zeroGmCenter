package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class PageFormSchema {
  private static final List<String> RULES = List.of("visibleWhen", "disabledWhen", "requiredWhen");
  private static final Set<String> OPERATORS = Set.of("eq", "ne", "in", "notIn", "empty", "notEmpty");
  private static final long MAX_SAFE_INTEGER = 9007199254740991L;
  private static final int DEFAULT_MONEY_PLACES = 2;
  private static final int DEFAULT_REPEATABLE_LIMIT = 20;
  private static final Set<String> REPEATABLE_ITEM_TYPES = Set.of("text", "integer", "decimal", "switch", "select", "itemSelect");
  private static final Pattern EXACT_DECIMAL = Pattern.compile("-?\\d+(?:\\.(\\d+))?");
  private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern LOCAL_DATETIME = Pattern.compile(
      "\\d{4}-\\d{2}-\\d{2}T(?:[01]\\d|2[0-3]):[0-5]\\d(?::[0-5]\\d(?:\\.\\d{1,3})?)?");

  private PageFormSchema() {}

  static void validate(JsonNode component, String type, String path) {
    Map<String, JsonNode> fields = "form".equals(type) ? formFields(component.get("fields"), path) : Map.of();
    JsonNode source = component.path("dataSource");
    for (var entry : fields.entrySet()) {
      JsonNode field = entry.getValue();
      if ("attachment".equals(field.path("type").asText()) && (!"command".equals(source.path("type").asText())
          || field.hasNonNull("defaultValue") || field.hasNonNull("remote")))
        throw new IllegalArgumentException(path + " 的文本附件需要命令表单和现场上传（" + entry.getKey() + "）");
    }
    if (source.has("formInputMode") && (!"form".equals(type) || !"bindings".equals(source.path("formInputMode").asText())))
      throw new IllegalArgumentException(path + " 的表单提交方式无效");
    JsonNode params = source.get("params");
    if (params == null) return;
    if (!params.isObject()) throw new IllegalArgumentException(path + " 的请求参数无效");
    params.fields().forEachRemaining(entry -> {
      JsonNode binding = entry.getValue();
      String reference = binding.path("key").asText("");
      boolean valid = switch (binding.path("source").asText()) {
        case "static" -> true;
        case "scope", "url" -> binding.path("key").isTextual() && !reference.isBlank();
        case "field" -> binding.path("key").isTextual() && fields.containsKey(reference);
        case "output" -> "form".equals(type) && "command".equals(source.path("type").asText())
            && !fields.containsKey(entry.getKey()) && !binding.has("value")
            && text(binding, "key") && text(binding, "componentId");
        default -> false;
      };
      if (entry.getKey().isBlank() || !valid)
        throw new IllegalArgumentException(path + " 的请求参数绑定无效（" + entry.getKey() + "）");
    });
  }

  static void remoteModules(JsonNode component, java.util.function.Consumer<String> check,
      java.util.function.Consumer<String> checkItems) {
    for (JsonNode field : component.path("fields")) {
      if ("itemSelect".equals(field.path("type").asText()))
        checkItems.accept(field.path("itemOptionsModule").textValue());
      if ("repeatable".equals(field.path("type").asText())) {
        for (JsonNode item : field.path("itemFields"))
          if ("itemSelect".equals(item.path("type").asText())) checkItems.accept(item.path("itemOptionsModule").textValue());
      }
      JsonNode remote = field.path("remote");
      for (String name : List.of("options", "validation")) {
        JsonNode lookup = remote.get(name);
        if (lookup != null) check.accept(lookup.path("moduleKey").textValue());
      }
    }
  }

  private static Map<String, JsonNode> formFields(JsonNode fields, String path) {
    if (fields == null) return Map.of();
    if (!fields.isArray()) throw new IllegalArgumentException(path + " 的表单字段无效");
    Map<String, JsonNode> byKey = new LinkedHashMap<>();
    for (JsonNode field : fields) {
      String key = field.path("key").asText("");
      if (!field.path("key").isTextual() || key.isBlank() || byKey.putIfAbsent(key, field) != null)
        throw new IllegalArgumentException(path + " 的表单字段标识为空或重复");
      validateNumericField(field, key);
      validateChoiceField(field, key);
      validateDateRange(field, key);
      validateRepeatable(field, key);
      String type = field.path("type").asText();
      if (Set.of("playerSelect", "zoneSelect", "itemSelect").contains(type) && field.hasNonNull("defaultValue")
          && !"".equals(field.path("defaultValue").textValue()))
        throw new IllegalArgumentException("请在当前游戏范围选择目标（" + key + "）");
      if ("itemSelect".equals(type) && !text(field, "itemOptionsModule"))
        throw new IllegalArgumentException("请选择物品目录读取模块（" + key + "）");
    }
    Set<String> visited = new HashSet<>();
    Set<String> visiting = new HashSet<>();
    for (String key : byKey.keySet()) visit(key, byKey, visited, visiting);
    return byKey;
  }

  private static void validateChoiceField(JsonNode field, String key) {
    String type = field.path("type").asText();
    JsonNode value = field.get("defaultValue");
    if ("switch".equals(type) && value != null && !value.isNull() && !value.isBoolean())
      throw new IllegalArgumentException("开关默认值无效（" + key + "）");
    boolean multiple = multipleChoice(type);
    if (!"radio".equals(type) && !multiple) return;
    JsonNode configured = field.path("options");
    if (!configured.isArray() || configured.isEmpty())
      throw new IllegalArgumentException("选择字段需要有效选项（" + key + "）");
    Set<String> options = new HashSet<>();
    for (JsonNode item : configured) {
      String option = item.textValue();
      if (option == null || option.isBlank() || !options.add(option))
        throw new IllegalArgumentException("选择字段需要有效且不重复的选项（" + key + "）");
    }
    if (value == null || value.isNull() || "".equals(value.textValue())) return;
    if (multiple) {
      if (!value.isArray()) throw new IllegalArgumentException("多选字段默认值应为数组（" + key + "）");
      Set<String> defaults = new HashSet<>();
      for (JsonNode item : value) {
        if (!options.contains(item.textValue()) || !defaults.add(item.textValue()))
          throw new IllegalArgumentException("多选字段默认值无效（" + key + "）");
      }
    } else if (!options.contains(value.textValue())) {
      throw new IllegalArgumentException("单选字段默认值无效（" + key + "）");
    }
  }

  private static boolean multipleChoice(String type) {
    return "multiSelect".equals(type) || "checkboxGroup".equals(type);
  }

  private static void validateDateRange(JsonNode field, String key) {
    if (!"dateRange".equals(field.path("type").asText())) return;
    String mode = field.has("rangeMode") ? field.path("rangeMode").asText() : "date";
    if (!"date".equals(mode) && !"datetime".equals(mode))
      throw new IllegalArgumentException("日期范围配置无效（" + key + "）");
    JsonNode value = field.get("defaultValue");
    if (value == null || value.isNull() || "".equals(value.textValue())) return;
    String from = value.path("from").textValue(), to = value.path("to").textValue();
    if (!value.isObject() || value.size() != 2 || from == null || to == null || !validRange(from, to, mode))
      throw new IllegalArgumentException("日期范围默认值无效（" + key + "）");
  }

  private static boolean validRange(String from, String to, String mode) {
    boolean timed = "datetime".equals(mode);
    Pattern pattern = timed ? LOCAL_DATETIME : ISO_DATE;
    if (!pattern.matcher(from).matches() || !pattern.matcher(to).matches()
        || from.startsWith("0000") || to.startsWith("0000")) return false;
    try {
      return timed
          ? !LocalDateTime.parse(from).isAfter(LocalDateTime.parse(to))
          : !LocalDate.parse(from).isAfter(LocalDate.parse(to));
    } catch (DateTimeParseException invalid) {
      return false;
    }
  }

  private static void validateNumericField(JsonNode field, String key) {
    validateNumericField(field, field.get("defaultValue"), key);
  }

  private static void validateNumericField(JsonNode field, JsonNode value, String key) {
    String type = field.path("type").asText();
    long scale = DEFAULT_MONEY_PLACES;
    if ("money".equals(type) && field.has("decimalPlaces")) {
      JsonNode places = field.get("decimalPlaces");
      if (!safeInteger(places) || places.longValue() < 0)
        throw new IllegalArgumentException("金额小数位配置无效（" + key + "）");
      scale = places.longValue();
    }
    if (value == null || value.isNull() || "".equals(value.textValue())) return;
    if ("integer".equals(type) && !safeInteger(value))
      throw new IllegalArgumentException("整数默认值无效（" + key + "）");
    if ("decimal".equals(type) || "money".equals(type)) {
      var decimal = EXACT_DECIMAL.matcher(value.isTextual() ? value.textValue() : "");
      if (!decimal.matches() || ("money".equals(type) && decimal.group(1) != null && decimal.group(1).length() > scale))
        throw new IllegalArgumentException("小数默认值或精度无效（" + key + "）");
    }
  }

  private static void validateRepeatable(JsonNode field, String key) {
    if (!"repeatable".equals(field.path("type").asText())) return;
    JsonNode max = field.get("maxItems");
    if (max != null && (!safeInteger(max) || max.longValue() < 1))
      throw new IllegalArgumentException("明细表单最大条数无效（" + key + "）");
    long limit = max == null ? DEFAULT_REPEATABLE_LIMIT : max.longValue();
    JsonNode items = field.path("itemFields");
    if (!items.isArray() || items.isEmpty()) throw new IllegalArgumentException("明细表单需要子字段（" + key + "）");

    Map<String, JsonNode> fields = new LinkedHashMap<>();
    for (JsonNode item : items) {
      String name = item.path("key").textValue();
      if (!text(item, "key") || !text(item, "label") || !REPEATABLE_ITEM_TYPES.contains(item.path("type").asText())
          || item.hasNonNull("remote") || RULES.stream().anyMatch(item::hasNonNull)
          || fields.putIfAbsent(name, item) != null)
        throw new IllegalArgumentException("明细表单包含不支持或重复的子字段（" + key + "）");
      if ("select".equals(item.path("type").asText())) validateItemOptions(item, name);
      if ("itemSelect".equals(item.path("type").asText()) && !text(item, "itemOptionsModule"))
        throw new IllegalArgumentException("请选择物品目录读取模块（" + name + "）");
      validateItemValue(item, item.get("defaultValue"), name);
    }
    JsonNode defaults = field.get("defaultValue");
    if (defaults == null || defaults.isNull() || "".equals(defaults.textValue())) return;
    if (!defaults.isArray() || defaults.size() > limit)
      throw new IllegalArgumentException("明细表单默认条数无效（" + key + "）");
    for (JsonNode row : defaults) {
      if (!row.isObject()) throw new IllegalArgumentException("明细表单默认行无效（" + key + "）");
      row.fields().forEachRemaining(entry -> {
        JsonNode item = fields.get(entry.getKey());
        if (item == null) throw new IllegalArgumentException("明细表单默认行包含未知字段（" + key + "）");
        validateItemValue(item, entry.getValue(), entry.getKey());
      });
    }
  }

  private static void validateItemOptions(JsonNode item, String key) {
    JsonNode options = item.path("options");
    Set<String> unique = new HashSet<>();
    if (!options.isArray() || options.isEmpty()) throw new IllegalArgumentException("明细选择字段需要有效选项（" + key + "）");
    for (JsonNode option : options) {
      if (!option.isTextual() || option.asText().isBlank() || !unique.add(option.textValue()))
        throw new IllegalArgumentException("明细选择字段需要有效且不重复的选项（" + key + "）");
    }
  }

  private static void validateItemValue(JsonNode item, JsonNode value, String key) {
    if (value == null || value.isNull() || "".equals(value.textValue())) return;
    boolean valid = switch (item.path("type").asText()) {
      case "text" -> value.isTextual();
      case "switch" -> value.isBoolean();
      case "itemSelect" -> false;
      case "select" -> value.isTextual() && java.util.stream.StreamSupport.stream(item.path("options").spliterator(), false)
          .anyMatch(option -> value.textValue().equals(option.textValue()));
      default -> true;
    };
    if (!valid) throw new IllegalArgumentException("明细子字段默认值无效（" + key + "）");
    validateNumericField(item, value, key);
  }

  private static boolean safeInteger(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToLong()
        && value.longValue() >= -MAX_SAFE_INTEGER && value.longValue() <= MAX_SAFE_INTEGER;
  }

  private static void visit(String key, Map<String, JsonNode> fields, Set<String> visited, Set<String> visiting) {
    if (visited.contains(key)) return;
    if (!visiting.add(key)) throw new IllegalArgumentException("表单联动包含循环依赖（" + key + "）");
    JsonNode field = fields.get(key);
    for (String name : RULES) {
      JsonNode rule = field.get(name);
      if (rule == null) continue;
      String op = rule.path("op").asText();
      String source = rule.path("field").asText();
      if (!rule.path("field").isTextual() || !fields.containsKey(source) || !OPERATORS.contains(op)
          || (("in".equals(op) || "notIn".equals(op)) && !rule.path("value").isArray()))
        throw new IllegalArgumentException("表单联动条件无效（" + key + "）");
      if (multipleChoice(fields.get(source).path("type").asText()) && ("eq".equals(op) || "ne".equals(op)))
        throw new IllegalArgumentException("多选字段使用列表或空值条件（" + source + "）");
      if ("dateRange".equals(fields.get(source).path("type").asText()) && !"empty".equals(op) && !"notEmpty".equals(op))
        throw new IllegalArgumentException("日期范围使用空值条件（" + source + "）");
      if ("repeatable".equals(fields.get(source).path("type").asText()) && !"empty".equals(op) && !"notEmpty".equals(op))
        throw new IllegalArgumentException("明细表单使用空值条件（" + source + "）");
      if ("attachment".equals(fields.get(source).path("type").asText()) && !"empty".equals(op) && !"notEmpty".equals(op))
        throw new IllegalArgumentException("附件使用空值条件（" + source + "）");
      visit(source, fields, visited, visiting);
    }
    JsonNode remote = field.path("remote");
    JsonNode options = remote.get("options");
    JsonNode validation = remote.get("validation");
    String type = field.path("type").asText();
    if ("treeSelect".equals(type) && (!text(remote.path("options"), "parentField")
        || java.util.stream.Stream.of("valueField", "labelField", "parentField")
            .map(options::path).map(JsonNode::asText).distinct().count() != 3))
      throw new IllegalArgumentException("树选择需要独立的标识、名称和父节点字段（" + key + "）");
    if (options != null) {
      if (!Set.of("select", "treeSelect").contains(type) || !lookup(options) || !text(options, "valueField") || !text(options, "labelField"))
        throw new IllegalArgumentException("远程选项配置无效（" + key + "）");
      if (field.hasNonNull("defaultValue") && !"".equals(field.path("defaultValue").textValue()))
        throw new IllegalArgumentException("远程选项需要在表单中选择（" + key + "）");
      if (options.has("fromField")) {
        String from = options.path("fromField").textValue();
        JsonNode source = fields.get(from);
        if (source == null || Set.of("password", "attachment").contains(source.path("type").asText()))
          throw new IllegalArgumentException("远程选项引用的字段无效（" + key + "）");
        visit(from, fields, visited, visiting);
      }
    }
    if (validation != null && (!lookup(validation) || "password".equals(field.path("type").asText())))
      throw new IllegalArgumentException("远程校验配置无效（" + key + "）");
    visiting.remove(key);
    visited.add(key);
  }

  private static boolean lookup(JsonNode node) {
    return text(node, "moduleKey") && text(node, "parameter") && text(node, "path");
  }

  private static boolean text(JsonNode node, String key) {
    String value = node.path(key).textValue();
    return value != null && !value.isBlank() && value.length() <= 200;
  }
}
