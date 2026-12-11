package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.Aggregation;
import com.gmweb.model.ApiDefinition;
import com.gmweb.model.PageDefinition;
import com.gmweb.questions.QuestionService;
import com.gmweb.questions.PageQueryFilters;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import org.springframework.stereotype.Service;

import java.util.Iterator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Validates the deliberately small, data-only page schema. No executable content is accepted. */
@Service
public class PageSchemaValidator {
  private static final Set<String> COMPONENTS = Set.of("text", "stats", "table", "chart", "record", "outline", "form", "button", "container");
  private static final Set<String> QUERY_COMPONENTS = Set.of("stats", "table", "chart", "record", "outline");
  private static final Set<String> RECORD_MODES = Set.of("details", "status", "progress");
  private static final Set<String> CHART_MODES = Set.of("bar", "line", "pie");
  private static final Set<String> CONTAINER_MODES = Set.of("grid", "cards", "split", "tabs", "accordion", "steps", "dialog", "drawer");
  private static final Set<String> SPLIT_WIDTHS = Set.of("equal", "left-wide", "right-wide");
  private static final int MAX_COMPONENTS = 50;
  static final int MAX_DEPTH = 5;
  private static final Set<String> FORBIDDEN = Set.of("url", "baseurl", "script", "html", "jsx", "expression", "dangerouslysetinnerhtml");
  private enum Mode { DRAFT, PUBLISH, RUNTIME }
  private final ObjectMapper mapper;
  private final DynamicApiExecutionService modules;
  private final DataSourceRepository dataSources;
  private final QuestionService savedQueries;
  private final CommandDefinitionRepository commands;

  public PageSchemaValidator(ObjectMapper mapper, DynamicApiExecutionService modules, DataSourceRepository dataSources,
      QuestionService savedQueries, CommandDefinitionRepository commands) {
    this.mapper = mapper;
    this.modules = modules;
    this.dataSources = dataSources;
    this.savedQueries = savedQueries;
    this.commands = commands;
  }

  public JsonNode parseAndValidate(PageDefinition page) {
    return validate(page, Mode.DRAFT);
  }

  public JsonNode validateForPublish(PageDefinition page) {
    return validate(page, Mode.PUBLISH);
  }

  public JsonNode validateSnapshot(PageDefinition page) {
    return validate(page, Mode.RUNTIME);
  }

  private JsonNode validate(PageDefinition page, Mode mode) {
    if (page == null || page.getConfigJson() == null || page.getConfigJson().isBlank()) {
      throw new IllegalArgumentException("configJson is required");
    }
    if (page.getConfigJson().length() > 8000) throw new IllegalArgumentException("configJson is too large");
    final JsonNode root;
    try { root = mapper.readTree(page.getConfigJson()); }
    catch (Exception e) { throw new IllegalArgumentException("configJson must be valid JSON"); }
    validateNode(root, "$", 0);
    if (!root.isObject()) throw new IllegalArgumentException("configJson must be an object");
    JsonNode version = root.get("version");
    if (version == null || !version.isIntegralNumber() || version.asInt() != 1) throw new IllegalArgumentException("configJson.version must be 1");
    JsonNode components = root.get("components");
    if (components == null || !components.isArray() || components.isEmpty()) {
      throw new IllegalArgumentException("configJson.components must contain 1 to 50 items");
    }
    JsonNode layout = root.get("layout");
    if (layout != null && !(layout.isTextual() || layout.isObject())) throw new IllegalArgumentException("configJson.layout is invalid");
    if (layout != null && layout.isObject()) validateLayout(layout);
    if (root.has("sourceAsset")) validateAssetReference(root.get("sourceAsset"));
    validateComponents(components, "$.components", mode, 1, new HashSet<>());
    var commandInputs = new HashMap<String, JsonNode>();
    PageOutputBindings.validate(components, (source, parameter) -> mode == Mode.RUNTIME || "array".equals(
        commandInputs.computeIfAbsent(source.path("commandKey").asText(), this::publishedCommandInputs)
            .path(parameter).path("type").asText()));
    return root;
  }

  private void validateComponents(JsonNode items, String path, Mode mode, int depth, Set<String> ids) {
    if (depth > MAX_DEPTH && !items.isEmpty()) throw new IllegalArgumentException("页面组件嵌套不得超过 5 层");
    for (int i = 0; i < items.size(); i++) validateComponent(items.get(i), path + "[" + i + "]", mode, depth, ids);
  }

  private void validateComponent(JsonNode node, String path, Mode mode, int depth, Set<String> ids) {
    if (!node.isObject()) throw new IllegalArgumentException(path + " must be an object");
    if (!ids.add(requireText(node, "id", path))) throw new IllegalArgumentException(path + " 的组件标识重复");
    if (ids.size() > MAX_COMPONENTS) throw new IllegalArgumentException("页面最多包含 50 个组件");
    if (node.has("sourceAsset")) validateAssetReference(node.get("sourceAsset"));
    String type = requireText(node, "type", path).toLowerCase(Locale.ROOT);
    if (!COMPONENTS.contains(type)) throw new IllegalArgumentException(path + ".type is not supported");
    if (mode != Mode.RUNTIME && node.has("exportable")) {
      var flag = node.path("exportable");
      var source = node.path("dataSource");
      var dataPath = node.path("dataPath");
      boolean directResult = dataPath.isMissingNode() || (dataPath.isTextual() && dataPath.asText().isEmpty());
      boolean savedQueryTable = "table".equals(type) && "query".equals(source.path("type").asText())
          && source.path("queryFilters").isEmpty() && directResult;
      if (!flag.isBoolean() || (flag.booleanValue() && !savedQueryTable))
        throw new IllegalArgumentException(path + " 的导出需要直接绑定保存查询");
    }
    if (node.has("permissions") && (!node.get("permissions").isArray()
        || java.util.stream.StreamSupport.stream(node.get("permissions").spliterator(), false)
            .anyMatch(permission -> !permission.isTextual() || permission.asText().isBlank())))
      throw new IllegalArgumentException(path + ".permissions is invalid");
    if ("container".equals(type)) {
      JsonNode children = node.get("children");
      if (children == null || !children.isArray() || node.has("dataSource"))
        throw new IllegalArgumentException(path + " 的容器配置无效");
      if (node.has("containerMode") && !CONTAINER_MODES.contains(node.path("containerMode").asText()))
        throw new IllegalArgumentException(path + " 的容器展示方式无效");
      if (node.has("splitWidth") && (!"split".equals(node.path("containerMode").asText())
          || !SPLIT_WIDTHS.contains(node.path("splitWidth").asText())))
        throw new IllegalArgumentException(path + " 的分栏比例无效");
      if (node.has("childLayout")) {
        if (!node.get("childLayout").isObject()) throw new IllegalArgumentException(path + " 的容器栅格无效");
        validateLayout(node.get("childLayout"));
      }
      validateComponents(children, path + ".children", mode, depth + 1, ids);
      return;
    }
    if (node.has("children") || node.has("containerMode") || node.has("splitWidth"))
      throw new IllegalArgumentException(path + " 只有容器可以包含子组件");
    if (type.equals("text")) {
      if (node.has("content") && !node.get("content").isTextual()) throw new IllegalArgumentException(path + ".content must be text");
      return;
    }
    if (mode != Mode.RUNTIME) {
      PageFormSchema.validate(node, type, path);
      if ("form".equals(type)) PageFormSchema.remoteModules(node,
          module -> validateModule(module, "table", path, mode == Mode.PUBLISH),
          module -> {
            if (!modules.availableItemCatalogue(TenantContext.require(), module, mode == Mode.PUBLISH))
              throw new IllegalArgumentException(path + " 需要绑定有效的游戏物品目录模块");
          });
    }
    JsonNode source = node.get("dataSource");
    if (source != null) {
      if (!source.isObject()) throw new IllegalArgumentException(path + ".dataSource must be an object");
      String sourceType = source.has("type") ? requireText(source, "type", path + ".dataSource").toLowerCase(Locale.ROOT) : "module";
      if (!Set.of("module", "datasource", "query", "command", "page").contains(sourceType)) throw new IllegalArgumentException(path + ".dataSource.type is not supported");
      if ("chart".equals(type) && !"query".equals(sourceType)) throw new IllegalArgumentException(path + " 的图表需要保存的聚合查询");
      if ("record".equals(type) && !"query".equals(sourceType)) throw new IllegalArgumentException(path + " 的记录展示需要保存的查询");
      if ("outline".equals(type) && !"query".equals(sourceType)) throw new IllegalArgumentException(path + " 的时间线或树需要保存的查询");
      if ("module".equals(sourceType)) {
        String module = requireText(source, "moduleKey", path + ".dataSource");
        if (mode != Mode.RUNTIME) validateModule(module, type, path, mode == Mode.PUBLISH);
      } else if ("query".equals(sourceType)) {
        validateQuery(node, source, type, path, mode);
      } else if ("command".equals(sourceType)) {
        validateCommand(node, source, type, path, mode);
      } else if ("page".equals(sourceType)) {
        String route = requireText(source, "pageRoute", path + ".dataSource");
        if (!"button".equals(type) || route.length() > 500 || !route.matches("/custom(/[a-zA-Z0-9_-]+)+") || source.has("params"))
          throw new IllegalArgumentException(path + " 的跳转需要选择自定义页面");
      } else {
        JsonNode id = source.get("id");
        if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0
            || (mode != Mode.RUNTIME && dataSources.findByTenantIdAndId(TenantContext.require(), id.asLong())
                .filter(com.gmweb.model.DataSource::isEnabled).isEmpty()))
          throw new IllegalArgumentException(path + ".dataSource.id is unavailable");
      }
    } else {
      throw new IllegalArgumentException(path + ".dataSource is required");
    }
    if (node.has("columns") && !node.get("columns").isArray()) throw new IllegalArgumentException(path + ".columns must be an array");
    if (node.has("parameters") && !node.get("parameters").isObject()) throw new IllegalArgumentException(path + ".parameters must be an object");
  }

  private static void validateAssetReference(JsonNode reference) {
    if (!reference.isObject()) throw new IllegalArgumentException("模板引用无效");
    versionNumber(reference, "id", 1);
    versionNumber(reference, "revision", 1);
  }

  private void validateCommand(JsonNode component, JsonNode source, String type, String path, Mode mode) {
    if (!Set.of("form", "button").contains(type))
      throw new IllegalArgumentException(path + " 需要使用操作表单或按钮绑定命令");
    String key = requireText(source, "commandKey", path + ".dataSource");
    if (!key.matches("[a-z0-9][a-z0-9._-]{0,159}")) throw new IllegalArgumentException("命令标识无效");
    long version = versionNumber(source, "version", 0);
    if (mode == Mode.RUNTIME) return;
    var command = commands.findByTenantIdAndCommandKey(TenantContext.require(), key)
        .filter(candidate -> "PUBLISHED".equals(candidate.getStatus()))
        .orElseThrow(() -> new IllegalArgumentException("页面引用的命令不可用"));
    if (command.getVersion() != version)
      throw new OperationConflictException("页面引用的命令版本已变更，请重新选择命令");
    for (JsonNode field : component.path("fields")) {
      if (!"attachment".equals(field.path("type").asText())) continue;
      String name = field.path("key").asText();
      if (!"form".equals(type) || !attachmentDeclared(command.getInputSchemaJson(), name))
        throw new IllegalArgumentException(path + " 的文本附件需要对应命令声明的字段（" + name + "）");
    }
  }

  private boolean attachmentDeclared(String schema, String name) {
    JsonNode declaration = inputProperties(schema).path(name);
    return "string".equals(declaration.path("type").asText())
        && declaration.path(CommandTaskAttachments.SCHEMA_MARKER).isBoolean()
        && declaration.path(CommandTaskAttachments.SCHEMA_MARKER).booleanValue();
  }

  private JsonNode publishedCommandInputs(String key) {
    return commands.findByTenantIdAndCommandKey(TenantContext.require(), key)
        .filter(command -> "PUBLISHED".equals(command.getStatus()))
        .map(command -> inputProperties(command.getInputSchemaJson())).orElseGet(mapper::createObjectNode);
  }

  private JsonNode inputProperties(String schema) {
    if (schema == null || schema.isBlank()) return mapper.createObjectNode();
    try {
      return mapper.readTree(schema).path("properties");
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      return mapper.createObjectNode();
    }
  }

  private void validateQuery(JsonNode component, JsonNode source, String type, String path, Mode mode) {
    if (!QUERY_COMPONENTS.contains(type) || source.has("params") || component.has("dataPath"))
      throw new IllegalArgumentException(path + " 的查询组件使用已保存查询的字段和参数");
    Set<String> filterKeys = PageBoundQueryService.filterKeys(source);
    long id = versionNumber(source, "id", 1);
    long version = versionNumber(source, "version", 0);
    JsonNode selected = component.get("columns");
    if (selected == null || !selected.isArray() || selected.isEmpty() || selected.size() > 30)
      throw new IllegalArgumentException(path + " 需要选择 1 到 30 个查询字段");
    if ("record".equals(type)) {
      String recordMode = component.path("recordMode").asText();
      if (!RECORD_MODES.contains(recordMode) || (!"details".equals(recordMode) && selected.size() != 1))
        throw new IllegalArgumentException(path + " 的记录展示需要有效模式，状态和进度只可选择一个字段");
    }
    Set<String> keys = new HashSet<>();
    for (JsonNode column : selected) {
      if (!column.isObject() || !keys.add(requireText(column, "key", path)))
        throw new IllegalArgumentException(path + " 的查询字段不能重复");
      requireText(column, "label", path);
    }
    if ("outline".equals(type)) validateOutline(component.path("outline"), keys, path);
    JsonNode chart = component.path("chart");
    String group = chart.path("group").asText();
    String metric = chart.path("metric").asText();
    if ("chart".equals(type) && (!CHART_MODES.contains(chart.path("mode").asText()) || keys.size() != 2
        || group.equals(metric) || !keys.contains(group) || !keys.contains(metric)))
      throw new IllegalArgumentException(path + " 的图表需要分组和指标");
    if (mode == Mode.RUNTIME) return;
    PreviewRequest definition = mode == Mode.DRAFT ? savedQueries.snapshot(id, version).definition()
        : savedQueries.releaseSnapshot(id, version).definition();
    PageQueryFilters.requireBindable(definition, filterKeys);
    if ("stats".equals(type) && (definition.aggregation() == null || !definition.aggregation().groups().isEmpty()))
      throw new IllegalArgumentException(path + " 的统计卡片需要无分组的聚合查询");
    if ("chart".equals(type) && (definition.aggregation() == null || !definition.aggregation().groups().contains(group)
        || java.util.stream.IntStream.range(0, definition.aggregation().metrics().size()).noneMatch(index -> Aggregation.alias(index).equals(metric))))
      throw new IllegalArgumentException(path + " 的图表轴与查询的分组或指标不匹配");
    Set<String> fields = new HashSet<>();
    if (definition.aggregation() == null) fields.addAll(definition.fields());
    else {
      fields.addAll(definition.aggregation().groups());
      for (int index = 0; index < definition.aggregation().metrics().size(); index++) fields.add(Aggregation.alias(index));
    }
    if (!fields.containsAll(keys)) throw new IllegalArgumentException("页面引用的查询字段不存在");
  }

  private void validateOutline(JsonNode outline, Set<String> selected, String path) {
    String label = requireText(outline, "label", path + ".outline");
    Set<String> fields = new HashSet<>();
    fields.add(label);
    switch (outline.path("mode").asText()) {
      case "timeline" -> {
        if (!fields.add(requireText(outline, "time", path + ".outline")))
          throw new IllegalArgumentException(path + " 的时间字段和显示名称字段必须不同");
      }
      case "tree" -> {
        String id = requireText(outline, "id", path + ".outline");
        String parent = requireText(outline, "parent", path + ".outline");
        if (id.equals(parent)) throw new IllegalArgumentException(path + " 的节点和父节点字段必须不同");
        fields.add(id);
        fields.add(parent);
      }
      default -> throw new IllegalArgumentException(path + " 的查询结果组织方式无效");
    }
    if (!selected.equals(fields)) throw new IllegalArgumentException(path + " 的查询结果字段映射无效");
  }

  private static long versionNumber(JsonNode source, String name, long minimum) {
    JsonNode number = source.get(name);
    if (number == null || !number.isIntegralNumber() || !number.canConvertToLong() || number.asLong() < minimum)
      throw new IllegalArgumentException("页面引用的标识或版本无效");
    return number.asLong();
  }

  private void validateModule(String module, String type, String path, boolean requirePublished) {
    ApiDefinition api = modules.availableModule(TenantContext.require(), module, requirePublished);
    if (api == null) throw new IllegalArgumentException(path + ".dataSource.moduleKey has no published API binding");
    if (requirePublished && Set.of("stats", "table").contains(type) && !"GET".equalsIgnoreCase(api.getMethod()))
      throw new IllegalArgumentException(path + " 的读取组件只能绑定 GET 模块");
  }

  private void validateLayout(JsonNode layout) {
    validateGrid(layout, "columns", 24);
    validateGrid(layout, "tabletColumns", 24);
    validateGrid(layout, "mobileColumns", 24);
    if (layout.has("gap") && (!layout.get("gap").isIntegralNumber() || layout.get("gap").asInt() < 0 || layout.get("gap").asInt() > 64)) throw new IllegalArgumentException("configJson.layout.gap is invalid");
  }

  private void validateGrid(JsonNode node, String key, int max) {
    if (node.has(key) && (!node.get(key).isIntegralNumber() || node.get(key).asInt() < 1 || node.get(key).asInt() > max)) throw new IllegalArgumentException("configJson.layout." + key + " is invalid");
  }

  private String requireText(JsonNode node, String field, String path) {
    JsonNode value = node.get(field);
    if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > 200) {
      throw new IllegalArgumentException(path + "." + field + " must be non-empty text");
    }
    return value.asText();
  }

  private void validateNode(JsonNode node, String path, int depth) {
    if (node == null) throw new IllegalArgumentException("configJson is required");
    if (depth > 32) throw new IllegalArgumentException("页面配置 JSON 嵌套过深");
    if (node.isTextual()) {
      String key = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
      if (FORBIDDEN.contains(key)) throw new IllegalArgumentException(path + " is not allowed");
      if (node.asText().length() > 2000) throw new IllegalArgumentException(path + " is too long");
    } else if (node.isArray()) {
      if (node.size() > 100) throw new IllegalArgumentException(path + " has too many items");
      for (int i = 0; i < node.size(); i++) validateNode(node.get(i), path + "[" + i + "]", depth + 1);
    } else if (node.isObject()) {
      Iterator<String> names = node.fieldNames();
      while (names.hasNext()) {
        String name = names.next();
        if (FORBIDDEN.contains(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException(path + "." + name + " is not allowed");
        validateNode(node.get(name), path + "." + name, depth + 1);
      }
    }
  }
}
