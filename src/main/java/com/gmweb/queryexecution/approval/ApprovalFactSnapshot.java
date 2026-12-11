package com.gmweb.queryexecution.approval;

import com.gmweb.datasource.TimeBucket;
import com.gmweb.datasource.ConditionGroup;
import com.gmweb.datasource.RelativeTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 完整审批事实快照（R5 §3.1 F-1..F-11，创建时冻结）。不可变输入边界，
 * 不是 HTTP DTO；后续受理适配器负责以服务端事实构造，本模块不读
 * SecurityContext、数据库、文件、网络或时钟。
 *
 * <p>与 {@link ApprovalFacts}（仅判定事实）分开：本快照承载指纹绑定的
 * 全部事实，不参与三值判定。必需身份/版本/戳/结构缺失（null/空白）即输入
 * 错误；合法的可选 null（scheduleId、聚合、过滤值、Context 槽位）以显式
 * 类型表达，不与缺失必需事实混淆。
 *
 * <p>深层所有权（R5 §3.6）：容器在构造时防御复制为不可变结构，来源容器
 * 事后变化不改变本快照与指纹。F-5 查询/范围采用独立类型化规范值模型
 * （{@link CanonicalQuery}），不接收未经解析的 specJson/toString。
 *
 * <p>默认字符串表示（R5 §3.6 安全边界）：本 record 及全部嵌套 record 的
 * toString 只输出受控类别标记，不展开 owner/范围/过滤值/时间等任何字段值、
 * 不输出原始规范字节或完整快照；类型化访问器、不可变性与指纹行为不受影响。
 *
 * @param tenantId F-1 租户
 * @param owner F-2 主体；手动与计划均必填
 * @param scheduleId F-2 可选计划身份；手动无计划为 null，与任何计划身份不同
 * @param questionId F-3 查询 ID
 * @param questionVersion F-3 查询版本
 * @param datasetId F-4 数据集 ID
 * @param query F-5 查询定义规范化内容（类型化规范值，含具体范围与执行戳）
 * @param policyStamp F-6 服务端已计算的字段及脱敏策略戳（本模块不重新授权）
 * @param format F-7 导出格式
 * @param budget F-8 已归一化冻结预算（本模块不按当前 limits 重估）
 * @param requestKey F-10 请求键（与租户/主体构成未来幂等锚；本模块不查锚）
 * @param rulesVersion F-11 审批规则版本（非空）
 */
public record ApprovalFactSnapshot(
    long tenantId,
    String owner,
    Long scheduleId,
    long questionId,
    long questionVersion,
    long datasetId,
    CanonicalQuery query,
    String policyStamp,
    ExportFormat format,
    ApprovalBudget budget,
    String requestKey,
    String rulesVersion) {

  /** 域前缀，与缓存键/旧链 canonicalRequest 指纹隔离（R5 §3.2）。 */
  public static final String DOMAIN = "gmweb.export.approval.v1";

  public ApprovalFactSnapshot {
    // 必需事实显式拒绝；错误消息仅类别，不含原始值（R5 §3.5）
    owner = requireText(owner, "owner");
    query = Objects.requireNonNull(query, "query 缺失：F-5 查询定义与执行戳为必需事实");
    policyStamp = requireText(policyStamp, "policyStamp");
    Objects.requireNonNull(format, "format 缺失：F-7 为必需事实");
    Objects.requireNonNull(budget, "budget 缺失：F-8 冻结预算为必需事实");
    requestKey = requireText(requestKey, "requestKey");
    rulesVersion = requireText(rulesVersion, "rulesVersion");
    // scheduleId 为合法可选：null = 手动无计划身份，与任何计划身份不同
  }

  private static String requireText(String value, String name) {
    Objects.requireNonNull(value, name + " 缺失：必需事实不可为 null");
    if (value.isBlank()) throw new IllegalArgumentException(name + " 不能为空或空白");
    return value;
  }

  /** 安全默认表示：仅类别标记，不展开任何事实字段值（R5 §3.5/§3.6）。 */
  @Override
  public String toString() {
    return "ApprovalFactSnapshot[protected]";
  }

  /** F-9 由格式能力导出（真源 {@link ExportFormat#executable()}，不可外部覆盖）。 */
  public boolean formatExecutable() {
    return format.executable();
  }

  /** 纯转换：仅替换 F-5 查询定义的新快照；本快照不变。 */
  public ApprovalFactSnapshot withQuery(CanonicalQuery replacement) {
    return new ApprovalFactSnapshot(tenantId, owner, scheduleId, questionId, questionVersion,
        datasetId, replacement, policyStamp, format, budget, requestKey, rulesVersion);
  }

  /**
   * F-5 查询定义规范化内容：类型化规范值模型。投影/过滤/排序为有序列表
   * （语义保序），ExecutionStamp.versions 为 map（键序稳定），具体范围以
   * 字符串键值对进入 context（键序排序、值类型显式），不以 SELF/CROSS
   * 枚举替代具体范围。
   *
   * <p>构造时先校验后防御复制，取得深层所有权；来源容器事后变化不影响本值。
   *
   * @param context F-5 范围上下文：game/environment/region/zone 具体键值
   * @param fields F-5 投影字段（有序）
   * @param filters F-5 过滤条件（有序，值可为 null = 判空操作符）
   * @param sort F-5 排序（有序，次序改变指纹必须改变）
   * @param aggregation F-5 聚合；无聚合为 null（与含指标的聚合不同）
   * @param limit F-5 查询行数上限
   * @param datasetId 执行戳 datasetId
   * @param routeId 执行戳 routeId
   * @param bindingId 执行戳 bindingId
   * @param connectionId 执行戳 connectionId
   * @param versions 执行戳全部版本项；完整版本结构为必需事实，null 构造即拒；
   *                 显式空 map 表示空版本集合（与缺失结构不同），真实业务版本
   *                 键完整性由后续适配器负责，本模块不猜键清单
   */
  public record CanonicalQuery(
      Map<String, CanonicalValue> context,
      List<String> fields,
      List<CanonicalFilter> filters,
      List<CanonicalSort> sort,
      CanonicalAggregation aggregation,
      long limit,
      long datasetId,
      long routeId,
      long bindingId,
      long connectionId,
      Map<String, Long> versions,
      CanonicalFilterGroup filterGroup) {

    public CanonicalQuery(Map<String, CanonicalValue> context, List<String> fields, List<CanonicalFilter> filters,
        List<CanonicalSort> sort, CanonicalAggregation aggregation, long limit, long datasetId, long routeId,
        long bindingId, long connectionId, Map<String, Long> versions) {
      this(context, fields, filters, sort, aggregation, limit, datasetId, routeId, bindingId, connectionId, versions, null);
    }

    public CanonicalQuery {
      Objects.requireNonNull(context, "context 缺失：F-5 具体范围为必需事实");
      Objects.requireNonNull(fields, "fields 缺失：F-5 投影为必需事实");
      Objects.requireNonNull(filters, "filters 缺失：F-5 过滤为必需事实");
      Objects.requireNonNull(sort, "sort 缺失：F-5 排序为必需事实");
      for (String field : fields) requireName(field, "fields");
      for (CanonicalSort item : sort)
        Objects.requireNonNull(item, "sort 含 null：排序项为必需结构");
      for (CanonicalFilter filter : filters)
        Objects.requireNonNull(filter, "filters 含 null：过滤项为必需结构");
      for (var entry : context.entrySet()) {
        requireName(entry.getKey(), "context 键");
        Objects.requireNonNull(entry.getValue(), "context 值缺失");
      }
      context = Map.copyOf(context);
      fields = List.copyOf(fields);
      filters = List.copyOf(filters);
      sort = List.copyOf(sort);
      // versions 为必需结构：null（缺失整个版本 map）构造即拒；
      // 显式空 map 合法，键值校验与防御复制保留
      Objects.requireNonNull(versions, "versions 缺失：F-5 执行戳完整版本结构为必需事实");
      for (var entry : versions.entrySet()) {
        requireName(entry.getKey(), "versions 键");
        Objects.requireNonNull(entry.getValue(), "versions 值缺失");
      }
      versions = Map.copyOf(versions);
      // aggregation 合法可选：null = 无聚合
    }

    private static void requireName(String value, String name) {
      Objects.requireNonNull(value, name + " 缺失");
      if (value.isBlank()) throw new IllegalArgumentException(name + " 不能为空或空白");
    }

    /** 安全默认表示：仅类别标记，不展开范围/过滤/执行戳字段值。 */
    @Override
    public String toString() {
      return "CanonicalQuery[protected]";
    }
  }

  public record CanonicalFilterGroup(ConditionGroup.Logic logic, List<CanonicalFilter> filters,
      List<CanonicalFilterGroup> groups, String nestedScopeField) {
    public CanonicalFilterGroup {
      Objects.requireNonNull(logic);
      filters = List.copyOf(filters);
      groups = List.copyOf(groups);
      if (logic.nested() != (nestedScopeField != null && !nestedScopeField.isBlank()))
        throw new IllegalArgumentException("同元素条件组的嵌套字段无效");
    }
    public CanonicalFilterGroup(ConditionGroup.Logic logic, List<CanonicalFilter> filters, List<CanonicalFilterGroup> groups) {
      this(logic, filters, groups, null);
    }
    @Override public String toString() { return "CanonicalFilterGroup[protected]"; }
  }

  /** 过滤条件规范值包含标量、IN 候选列表或相对时间区间。 */
  public record CanonicalFilter(String field, String operator, CanonicalValue value,
      List<CanonicalValue> candidates, CanonicalRelativeTime relativeTime) {

    public CanonicalFilter(String field, String operator, CanonicalValue value, List<CanonicalValue> candidates) {
      this(field, operator, value, candidates, null);
    }

    public CanonicalFilter {
      Objects.requireNonNull(field, "filter field 缺失");
      if (field.isBlank()) throw new IllegalArgumentException("filter field 不能为空或空白");
      Objects.requireNonNull(operator, "filter operator 缺失");
      if (operator.isBlank()) throw new IllegalArgumentException("filter operator 不能为空或空白");
      if (value != null && candidates != null)
        throw new IllegalArgumentException("过滤值与候选列表不能同时提供");
      if (relativeTime != null && (value != null || candidates != null))
        throw new IllegalArgumentException("相对时间条件不能同时提供标量值或候选列表");
      if (candidates != null) {
        if (candidates.isEmpty())
          throw new IllegalArgumentException("候选列表不能为空：判空用 null 值表达");
        for (CanonicalValue candidate : candidates)
          Objects.requireNonNull(candidate, "候选值缺失");
        candidates = List.copyOf(candidates);
      }
    }

    /** 安全默认表示：不展开字段名/操作符/过滤值原文。 */
    @Override
    public String toString() {
      return "CanonicalFilter[protected]";
    }
  }

  public record CanonicalRelativeTime(RelativeTime definition, RelativeTime.Bounds bounds) {
    public CanonicalRelativeTime {
      Objects.requireNonNull(definition);
      Objects.requireNonNull(bounds);
    }

    @Override public String toString() { return "CanonicalRelativeTime[protected]"; }
  }

  /** 排序规范值：字段 + 方向；所在列表位置即语义次序。 */
  public record CanonicalSort(String field, boolean descending) {
    public CanonicalSort {
      Objects.requireNonNull(field, "sort field 缺失");
      if (field.isBlank()) throw new IllegalArgumentException("sort field 不能为空或空白");
    }

    /** 安全默认表示：不展开排序字段名。 */
    @Override
    public String toString() {
      return "CanonicalSort[protected]";
    }
  }

  /** 聚合规范值：分组（有序）+ 指标（有序，至少一个）；COUNT 类指标 field 为 null。 */
  public record CanonicalAggregation(List<String> groups, List<CanonicalMetric> metrics,
      Map<String, TimeBucket> timeBuckets) {
    public CanonicalAggregation(List<String> groups, List<CanonicalMetric> metrics) {
      this(groups, metrics, Map.of());
    }

    public CanonicalAggregation {
      Objects.requireNonNull(groups, "aggregation groups 缺失");
      Objects.requireNonNull(metrics, "aggregation metrics 缺失");
      if (metrics.isEmpty()) throw new IllegalArgumentException("聚合必须至少含一个指标");
      for (String group : groups) {
        Objects.requireNonNull(group, "group 缺失");
        if (group.isBlank()) throw new IllegalArgumentException("group 不能为空或空白");
      }
      for (CanonicalMetric metric : metrics)
        Objects.requireNonNull(metric, "metric 缺失");
      timeBuckets = Map.copyOf(timeBuckets);
      if (!groups.containsAll(timeBuckets.keySet()))
        throw new IllegalArgumentException("时间分桶字段必须属于聚合分组");
      groups = List.copyOf(groups);
      metrics = List.copyOf(metrics);
    }

    /** 安全默认表示：不展开分组/指标字段名。 */
    @Override
    public String toString() {
      return "CanonicalAggregation[protected]";
    }
  }

  /** 聚合指标规范值：操作 + 字段（COUNT_ROWS 类无字段为 null）。 */
  public record CanonicalMetric(String operation, String field) {
    public CanonicalMetric {
      Objects.requireNonNull(operation, "metric operation 缺失");
      if (operation.isBlank()) throw new IllegalArgumentException("metric operation 不能为空或空白");
      // field 合法可选：COUNT_ROWS 类操作无字段
    }

    /** 安全默认表示：不展开操作/指标字段名。 */
    @Override
    public String toString() {
      return "CanonicalMetric[protected]";
    }
  }
}
