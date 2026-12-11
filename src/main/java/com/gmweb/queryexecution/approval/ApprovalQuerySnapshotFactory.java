package com.gmweb.queryexecution.approval;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.QuerySafety;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 查询事实纯适配器（H20-EXPORT-APPROVAL-QUERY-SNAPSHOT / R1；R5 §3.1 F-5）：
 * 将真实 {@link Spec}（含 {@link PreviewRequest} 与 {@link ExecutionStamp}）和
 * 显式服务端字段元数据 {@link Field} 列表转换为已验收的
 * {@link ApprovalFactSnapshot.CanonicalQuery}，供后续受理层组装完整
 * {@link ApprovalFactSnapshot} 并经 {@link ApprovalFingerprintCalculator} 计算指纹。
 *
 * <p>边界：无 IO、无 Spring 注册、无时钟/SecurityContext/数据库/网络访问；
 * 不构造许可、范围类别、敏感字段、估计结果等其他 ApprovalFacts，不采集
 * tenant/owner，不计算 policyStamp，不归一化预算或猜测 rulesVersion。
 * 服务端输入来源的真实性与授权校验仍由后续受理层负责——本纯函数的输入
 * 不是已完成授权的证明。
 *
 * <p>规范化真源：过滤/候选值先做精确运行时类型准入（String/Boolean、精确
 * Byte/Short/Integer/Long/BigInteger/BigDecimal、有限 Float/Double；未知
 * Number、Atomic 类型、可继承 BigInteger/BigDecimal 子类、容器与任意对象
 * 在调用 {@link QuerySafety} 之前拒绝，不调用其 toString/数值转换来验证），
 * 再调用现有 {@link QuerySafety#value(Field, Object)} 取得字段类型规范化
 * 结果（不复制解析规则），按其输出映射：INTEGER→{@link CanonicalValue.OfInt}
 * （精确 long，不做 double 转换）、DECIMAL→OfDecimal、BOOLEAN→OfBool、
 * STRING→OfString、DATE→规范 ISO 日期字符串 OfString、DATETIME→
 * {@link Instant#parse} 后 OfInstant（编码沿用已接受 epochMilli）。审批小数
 * 等值归一由 {@link CanonicalValue.OfDecimal} 承担，不照搬缓存保留 scale 规则。
 *
 * <p>判空语义：IS_NULL/NOT_NULL 不读取、不转换、不 toString 其被忽略的
 * raw value，输出 value 与 candidates 均为 null。IN 要求非空 List 候选并逐
 * 元素按字段类型规范化，输出保序、保留重复，不去重、不改集合语义。
 *
 * <p>字符串纪律：进入规范快照的全部字符串经
 * {@link ApprovalCanonicalEncoder#strictUtf8} 校验，孤立高/低代理项受控拒绝，
 * 合法补充平面字符保真；不 trim、不大小写折叠、不做 Unicode 归一化，null
 * 与空串不混同。错误消息只含类别，不含原始过滤值、凭据或完整输入。
 *
 * <p>所有权：全部输出经 {@link ApprovalFactSnapshot.CanonicalQuery} 构造器
 * 校验并防御复制；值均为新解析/规范化实例，不保留任何 raw 对象。来源容器
 * 在返回后变化不改变已产出快照与指纹。调用前提：调用期间输入稳定；本方法
 * 不承诺输入正被并发写时的跨容器原子快照。
 */
public final class ApprovalQuerySnapshotFactory {

  /** Context 四个固定成员键（RoutingContract.Context 真实成员；无 game/zone 别名）。 */
  private static final String CTX_ENVIRONMENT_ID = "environmentId";
  private static final String CTX_REGION_KEY = "regionKey";
  private static final String CTX_CHANNEL_KEY = "channelKey";
  private static final String CTX_ZONE_ID = "zoneId";

  private ApprovalQuerySnapshotFactory() {}

  /**
   * 将真实导出 Spec 与显式字段元数据转换为 F-5 查询事实。任何必需结构缺失、
   * 元数据缺失/歧义/类型缺失、Spec 与执行戳 datasetId 不一致或值域非法均
   * 受控拒绝；显式空 filters/sort/versions 合法，无 aggregation 合法。
   *
   * @param spec 真实导出 Spec（datasetId/definition/stamp 均为必需事实）
   * @param metadata 显式服务端字段元数据；字段名不得缺失或重复歧义
   * @return F-5 规范查询事实（不可变，深层所有权已取得）
   */
  public static ApprovalFactSnapshot.CanonicalQuery create(Spec spec, List<Field> metadata) {
    Objects.requireNonNull(spec, "spec 缺失：导出请求为必需事实");
    PreviewRequest definition =
        Objects.requireNonNull(spec.definition(), "definition 缺失：导出查询定义为必需事实");
    ExecutionStamp stamp =
        Objects.requireNonNull(spec.stamp(), "stamp 缺失：执行戳为必需事实");
    Map<String, Field> metadataByName = requireMetadata(metadata);
    requireStructure(definition);
    if (spec.datasetId() != stamp.datasetId())
      throw new IllegalArgumentException(
          "datasetId 不一致：Spec 与执行戳指向不同数据集，拒绝静默挑选");
    Map<String, Long> versions =
        Objects.requireNonNull(
            stamp.versions(), "versions 缺失：执行戳完整版本结构为必需事实");
    Map<String, CanonicalValue> context = encodeContext(definition.context());
    List<String> fields = encodeProjection(definition.fields(), metadataByName);
    var windows = spec.relativeTimeBounds().iterator();
    List<ApprovalFactSnapshot.CanonicalFilter> filters =
        encodeFilters(definition.filters(), metadataByName, windows);
    List<ApprovalFactSnapshot.CanonicalSort> sort = encodeSort(definition.sort(), metadataByName);
    ApprovalFactSnapshot.CanonicalAggregation aggregation =
        encodeAggregation(definition.aggregation(), metadataByName);
    for (String key : versions.keySet()) requireText(key, "versions 键");
    return new ApprovalFactSnapshot.CanonicalQuery(
        context, fields, filters, sort, aggregation, definition.limit(),
        stamp.datasetId(), stamp.routeId(), stamp.bindingId(), stamp.connectionId(), versions,
        definition.filterGroup() == null ? null : encodeGroup(definition.filterGroup(), metadataByName, windows));
  }

  private static ApprovalFactSnapshot.CanonicalFilterGroup encodeGroup(com.gmweb.datasource.ConditionGroup group,
      Map<String, Field> metadata, Iterator<RelativeTime.Bounds> windows) {
    if (group.nestedScopeField() != null && !requireField(metadata, group.nestedScopeField()).filterOnly())
      throw new IllegalArgumentException("同元素条件组需要选择嵌套数组字段");
    return new ApprovalFactSnapshot.CanonicalFilterGroup(group.logic(), encodeFilters(group.filters(), metadata, windows),
        group.groups().stream().map(child -> encodeGroup(child, metadata, windows)).toList(), group.nestedScopeField());
  }

  // ---- 结构缺失检查（必需结构不默认成空；显式空 filters/sort 合法） ----

  private static void requireStructure(PreviewRequest definition) {
    Objects.requireNonNull(definition.context(), "context 缺失：F-5 具体范围为必需事实");
    Objects.requireNonNull(definition.filters(), "filters 缺失：F-5 过滤为必需事实");
    Objects.requireNonNull(definition.sort(), "sort 缺失：F-5 排序为必需事实");
    if (definition.limit() < 1)
      throw new IllegalArgumentException("limit 非法：查询行数上限必须为正整数");
  }

  // ---- 显式字段元数据：缺失/重复歧义/null 字段/null 类型受控拒绝 ----

  private static Map<String, Field> requireMetadata(List<Field> metadata) {
    Objects.requireNonNull(metadata, "metadata 缺失：显式字段元数据为必需输入");
    Map<String, Field> byName = new LinkedHashMap<>();
    for (Field field : metadata) {
      Objects.requireNonNull(field, "metadata 含 null 字段条目");
      String name = field.name();
      requireText(name, "metadata 字段名");
      if (byName.putIfAbsent(name, field) != null)
        throw new IllegalArgumentException("metadata 字段名重复歧义，无法唯一定位字段类型");
      if (field.type() == null) throw new IllegalArgumentException("metadata 字段类型缺失");
      requireUtf8(name);
    }
    return byName;
  }

  private static Field requireField(Map<String, Field> metadata, String name) {
    Field field = metadata.get(name);
    if (field == null) throw new IllegalArgumentException("字段不在当前数据对象中");
    return field;
  }

  // ---- Context：四个固定键显式编码；null 槽位 OfNull，与空串不混同 ----

  private static Map<String, CanonicalValue> encodeContext(Context context) {
    Map<String, CanonicalValue> result = new LinkedHashMap<>();
    result.put(CTX_ENVIRONMENT_ID, longSlot(context.environmentId()));
    result.put(CTX_REGION_KEY, textSlot(context.regionKey()));
    result.put(CTX_CHANNEL_KEY, textSlot(context.channelKey()));
    result.put(CTX_ZONE_ID, longSlot(context.zoneId()));
    return result;
  }

  private static CanonicalValue longSlot(Long value) {
    return value == null ? new CanonicalValue.OfNull() : new CanonicalValue.OfInt(value);
  }

  private static CanonicalValue textSlot(String value) {
    if (value == null) return new CanonicalValue.OfNull();
    requireUtf8(value);
    return new CanonicalValue.OfString(value);
  }

  // ---- 投影：有序保留；元素非空白、在元数据中存在、严格 UTF-8 ----

  private static List<String> encodeProjection(List<String> fields, Map<String, Field> metadata) {
    Objects.requireNonNull(fields, "fields 缺失：F-5 投影为必需事实");
    if (fields.isEmpty())
      throw new IllegalArgumentException("fields 为空：导出投影至少需要一个字段");
    List<String> result = new ArrayList<>(fields.size());
    for (String name : fields) {
      requireText(name, "投影字段名");
      requireField(metadata, name);
      result.add(name);
    }
    return List.copyOf(result);
  }

  // ---- 过滤：操作符按 enum.name()；判空不触碰 raw value；IN 保序保重复 ----

  private static List<ApprovalFactSnapshot.CanonicalFilter> encodeFilters(
      List<Filter> filters, Map<String, Field> metadata, Iterator<RelativeTime.Bounds> windows) {
    List<ApprovalFactSnapshot.CanonicalFilter> result = new ArrayList<>(filters.size());
    for (Filter filter : filters) {
      Objects.requireNonNull(filter, "filters 含 null：过滤项为必需结构");
      String name = requireText(filter.field(), "过滤字段名");
      Field field = requireField(metadata, name);
      requireFilterScalar(field);
      Objects.requireNonNull(filter.operator(), "过滤操作符缺失");
      String operator = filter.operator().name();
      if (filter.usesRelativeTime()) {
        QuerySafety.validateRelativeTime(filter, field);
        result.add(new ApprovalFactSnapshot.CanonicalFilter(name, operator, null, null,
            new ApprovalFactSnapshot.CanonicalRelativeTime(filter.relativeTime(), windows.next())));
        continue;
      }
      if (filter.operator() == Operator.IS_NULL || filter.operator() == Operator.NOT_NULL) {
        // 被忽略的 raw value 不读取、不转换、不 toString：value/candidates 均为 null
        result.add(new ApprovalFactSnapshot.CanonicalFilter(name, operator, null, null));
        continue;
      }
      if (filter.operator() == Operator.IN) {
        result.add(new ApprovalFactSnapshot.CanonicalFilter(
            name, operator, null, encodeCandidates(filter.value(), field)));
        continue;
      }
      result.add(new ApprovalFactSnapshot.CanonicalFilter(
          name, operator, canonicalValue(field, filter.value()), null));
    }
    return List.copyOf(result);
  }

  private static List<CanonicalValue> encodeCandidates(Object raw, Field field) {
    if (!(raw instanceof List<?> candidates) || candidates.isEmpty())
      throw new IllegalArgumentException("IN 条件候选值应为非空列表");
    List<CanonicalValue> result = new ArrayList<>(candidates.size());
    for (Object candidate : candidates) result.add(canonicalValue(field, candidate));
    return List.copyOf(result);
  }

  private static void requireFilterScalar(Field field) {
    if (field.type() == ValueType.OBJECT
        || field.type() == ValueType.ARRAY
        || field.type() == ValueType.UNKNOWN)
      throw new IllegalArgumentException("过滤字段类型不支持条件过滤，须为标量字段");
  }

  // ---- 值转换：精确类型准入 → QuerySafety.value 真源规范化 → 类型映射 ----

  private static CanonicalValue canonicalValue(Field field, Object raw) {
    if (raw == null)
      throw new IllegalArgumentException("条件值为 null：空值判断请使用为空/不为空操作符");
    requireAdmissibleScalar(raw);
    Object normalized;
    try {
      normalized = QuerySafety.value(field, raw);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("条件值与字段类型不匹配，受控拒绝");
    }
    return switch (field.type()) {
      case INTEGER -> new CanonicalValue.OfInt((Long) normalized);
      case DECIMAL -> new CanonicalValue.OfDecimal((BigDecimal) normalized);
      case BOOLEAN -> new CanonicalValue.OfBool((Boolean) normalized);
      case STRING, DATE -> textValue((String) normalized);
      case DATETIME -> new CanonicalValue.OfInstant(Instant.parse((String) normalized));
      default -> throw new IllegalArgumentException("字段类型不支持条件值");
    };
  }

  /** 精确运行时类型准入：白名单外（未知 Number、Atomic、可继承数值子类、容器、任意对象）拒绝。 */
  private static void requireAdmissibleScalar(Object raw) {
    Class<?> type = raw.getClass();
    if (type == String.class || type == Boolean.class
        || type == Byte.class || type == Short.class || type == Integer.class
        || type == Long.class || type == BigInteger.class || type == BigDecimal.class)
      return;
    if (type == Float.class && Float.isFinite((Float) raw)) return;
    if (type == Double.class && Double.isFinite((Double) raw)) return;
    throw new IllegalArgumentException(
        "条件值必须为受支持的精确标量类型（字符串/布尔/精确整数或小数/有限浮点），未知数值或容器类型拒绝");
  }

  private static CanonicalValue textValue(String value) {
    requireUtf8(value);
    return new CanonicalValue.OfString(value);
  }

  // ---- 排序：有序保留；字段存在且严格 UTF-8 ----

  private static List<ApprovalFactSnapshot.CanonicalSort> encodeSort(
      List<Sort> sort, Map<String, Field> metadata) {
    List<ApprovalFactSnapshot.CanonicalSort> result = new ArrayList<>(sort.size());
    for (Sort item : sort) {
      Objects.requireNonNull(item, "sort 含 null：排序项为必需结构");
      String name = requireText(item.field(), "排序字段名");
      requireField(metadata, name);
      result.add(new ApprovalFactSnapshot.CanonicalSort(name, item.descending()));
    }
    return List.copyOf(result);
  }

  // ---- 聚合：不存在→null；COUNT_ROWS 仅 null/空串/空白 field 归一为 null；其他指标保留必需字段 ----

  private static ApprovalFactSnapshot.CanonicalAggregation encodeAggregation(
      Aggregation aggregation, Map<String, Field> metadata) {
    if (aggregation == null) return null;
    Objects.requireNonNull(aggregation.groups(), "aggregation groups 缺失：聚合分组为必需结构");
    Objects.requireNonNull(aggregation.metrics(), "aggregation metrics 缺失：聚合指标为必需结构");
    List<String> groups = new ArrayList<>(aggregation.groups().size());
    for (String group : aggregation.groups()) {
      requireText(group, "分组字段名");
      requireField(metadata, group);
      groups.add(group);
    }
    List<ApprovalFactSnapshot.CanonicalMetric> metrics =
        new ArrayList<>(aggregation.metrics().size());
    for (Aggregation.Metric metric : aggregation.metrics()) {
      Objects.requireNonNull(metric, "metrics 含 null：指标项为必需结构");
      Objects.requireNonNull(metric.operation(), "指标操作缺失");
      if (metric.operation() == Aggregation.Operation.COUNT_ROWS) {
        // 与真实 Aggregation.validate 字段规则对齐：非空白 field 受控拒绝，
        // 不静默吞掉非法基本结构；消息不含 field 值
        if (metric.field() != null && !metric.field().isBlank())
          throw new IllegalArgumentException("COUNT_ROWS 指标不需要指定字段");
        metrics.add(new ApprovalFactSnapshot.CanonicalMetric(metric.operation().name(), null));
        continue;
      }
      String name = requireText(metric.field(), "指标字段名");
      requireField(metadata, name);
      metrics.add(new ApprovalFactSnapshot.CanonicalMetric(metric.operation().name(), name));
    }
    aggregation.validateTimeBuckets(List.copyOf(metadata.values()));
    return new ApprovalFactSnapshot.CanonicalAggregation(groups, metrics, aggregation.timeBuckets());
  }

  // ---- 字符串纪律：严格 UTF-8（孤立代理项拒绝），空白必需文本拒绝 ----

  private static void requireUtf8(String value) {
    ApprovalCanonicalEncoder.strictUtf8(value);
  }

  private static String requireText(String value, String role) {
    Objects.requireNonNull(value, role + " 缺失");
    if (value.isBlank()) throw new IllegalArgumentException(role + " 不能为空白");
    requireUtf8(value);
    return value;
  }
}
