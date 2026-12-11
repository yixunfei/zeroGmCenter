package com.gmweb.queryexecution.approval;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.ExecutionLimits;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 受理事实装配边界（R5 §3.1、§9.1、§10.1；H20-EXPORT-APPROVAL-ADMISSION-FACT-SOURCE / R1）：
 * 把受理层<b>已验证</b>的调用方事实逐槽映射为已验收
 * {@link ExportApprovalFactsAdapter.Request}，职责单一——只做来源在场校验、
 * 事实一致性校验、防御复制与槽位映射，不复核事实采集过程，也不代行判定。
 *
 * <p>显式供给纪律（承接 FACTS-ADAPTER R2/V02 已接受边界）：装配必须显式提供
 * F-1..F-11 所需全部槽位及 sourceHttp/completeHttpPagination。布尔事实以
 * {@code Boolean} 三态收取：{@code null} 即"被省略"，受控拒绝
 * （{@code SOURCE_HTTP_OMITTED}/{@code COMPLETE_HTTP_PAGINATION_OMITTED}），
 * 不存在把省略静默当作 {@code false} 的缺省路径；已显式给出的布尔值原样透传，
 * 不得静默改写。文本事实（owner/requestKey/policyStamp）缺失、空白或含孤立
 * 代理项均受控拒绝。规则配置与估计上界缺失即拒绝：本边界<b>不构造</b>任何
 * {@link ApprovalRuleConfig} 或 {@link ExportSizeEstimator.Bounds} 缺省值——
 * P-1..P-7 未确认，不得伪造生产默认值；"没有规则"不是免审，也不是可装配状态。
 *
 * <p>不推断纪律：本边界没有任何"观测页计数/已见行数"输入槽位，不从客户端
 * 字段、{@code PreviewRequest.limit}（preview limit）、执行上限或全局默认值推导
 * 审批事实或规模上界；上界只能经 {@code sizeBounds} 槽位显式给出并由已验收
 * 估计器按形态消费（HTTP 聚合仍一律保守 UNKNOWN）。F-3 查询版本事实只取自
 * 服务端题面事实（{@link CallerFacts.QuestionFacts}），请求声明版本仅用于
 * 一致性检查，不一致即拒绝，绝不采纳声明值为事实。
 *
 * <p>一致性校验（任一不一致均拒绝，不静默挑选）：①请求声明版本 ≠ 题面当前
 * 版本 → {@code QUESTION_VERSION_MISMATCH}；②题面 datasetId ≠ Spec.datasetId()
 * → {@code DATASET_ID_MISMATCH}（F-4 与 F-5 来源指向不同数据集；Spec 与执行戳
 * 一致性仍由已验收快照工厂在适配时强制）；③计划身份与范围分类矛盾
 * （scheduleId 在场但范围非 {@code SCHEDULED_ON_BEHALF}，或反之）→
 * {@code SCOPE_IDENTITY_MISMATCH}；④非 HTTP 源声称具备完整 HTTP 分页协议 →
 * {@code PAGINATION_FACT_MISMATCH}（该事实对非 HTTP 源无意义，属事实错配；
 * HTTP 源缺失完整分页不是错配，是合法事实状态，由已接受判定器 REJECT）。
 *
 * <p>嵌套结构纪律（H20-ADMISSION-FACT-SOURCE-NESTED-MISSING-01）：Spec 的
 * 嵌套必需来源——{@code Spec.definition}、{@code Spec.stamp}、
 * {@code definition.context}、fields/filters/sort 容器与条目、执行戳
 * {@code versions} 容器与键值、{@code aggregation.groups/metrics} 容器与
 * 条目及其内部必需值（投影/过滤/排序/分组字段名文本、过滤操作符、指标
 * 操作，以及非 {@code COUNT_ROWS} 指标的 {@code field}）——任一缺失均以
 * {@code SPEC_STRUCTURE_MISSING} 在返回 Assembled 前统一受控拒绝；
 * 无校验 record 构造出的这些状态不引发 NullPointerException 或静默装配成
 * 不完整 Request，也不留待下游 {@code requireText}/字段查找阶段以未分类
 * IllegalArgumentException 表达。{@code COUNT_ROWS} 指标的 null/空串/空白
 * {@code field} 保持合法既有语义（由下游归一）。真实缺失绝不静默当作空
 * 集合或默认值；合法空集合（空 filters/sort/groups、显式空 versions）与
 * 合法无聚合（aggregation=null）仍可装配。结构验证器只返回分类结果，
 * 受控消息不含子字段名或任何输入值。
 *
 * <p>防御复制：装配取得的 {@link ExportApprovalFactsAdapter.Request} 对来源容器
 * 取得深层所有权——metadata 列表经 Request 构造器防御复制；Spec 记录树
 * （投影/过滤/排序/聚合/执行戳版本表）在本边界逐层复制，IN 候选值列表复制
 * 一层（经工厂准入的值均为不可变标量或标量列表）。装配完成后调用方修改
 * 原始 metadata/Spec 容器不影响已构造 Request 及其后续适配结果（指纹不变）。
 *
 * <p>边界：纯模块、无状态；无 IO、无 Spring 注册，不读时钟/SecurityContext/
 * 数据库/文件/网络/全局可变配置，不调用 TenantContext（租户事实由受理层经
 * 已验证上下文显式给出）；不接入 Controller/Store/Runner/Worker/Writer/
 * Repository；不做 SQL、迁移、审批 API、持久化、CAS、三入口事务、真实来源
 * 采集或真实导出。复用已验收纯模型（Request/Adapt、QuerySnapshot 工厂、
 * BudgetNormalizer、Fingerprint、Policy 判定器），不复制其算法。
 */
public final class ExportApprovalAdmissionFactSource {

  private ExportApprovalAdmissionFactSource() {}

  /**
   * 受理层已验证的调用方事实（显式、全量输入；本边界不重查其采集与可信性）。
   *
   * <p>布尔与身份槽位用包装类型表达三态：{@code null} = 来源缺失/被省略，
   * 装配受控拒绝；不存在省略组装 Builder，无任何缺省值。
   *
   * @param tenantId F-1 租户（受理层自已验证 TenantContext 显式给出）
   * @param owner F-2 主体（非空非空白，严格 UTF-8）
   * @param scheduleId F-2 可选计划身份；手动入口为 null（合法可选，
   *     与范围分类一致性由装配校验）
   * @param declaredQuestionVersion 请求声明的查询版本（仅用于一致性检查，
   *     不作为 F-3 事实来源）
   * @param question F-3/F-4 服务端题面事实（questionId/questionVersion/datasetId）
   * @param requestKey F-10 请求键（非空非空白，严格 UTF-8）
   * @param spec F-5 真实导出 Spec（装配时深层防御复制）
   * @param metadata 显式服务端字段元数据（不可含 null 条目；防御复制）
   * @param exportRequestPermitted 主体是否具备 export:request 许可（服务端已验证
   *     事实；null = 省略即拒绝）
   * @param fieldProfile 服务端已折叠的字段 EXPORT 维度投影
   * @param policyStamp F-6 服务端已计算的字段及脱敏策略戳（非空非空白）
   * @param scopeCategory 主体/数据范围分类（服务端事实）
   * @param sourceHttp 数据源是否 HTTP 类源（null = 省略即拒绝，不改写）
   * @param completeHttpPagination HTTP 源是否具备已登记完整分页协议
   *     （null = 省略即拒绝，不改写；非 HTTP 源声称 true 属事实错配）
   * @param format F-7 导出格式（可执行性真源为 {@link ExportFormat#executable()}）
   * @param requestedMaxRows 原始请求行上限；0=不指定，负值拒绝
   * @param requestedMaxBytes 原始请求字节上限；0=不指定，负值拒绝
   * @param currentExecutionLimits 当前执行上限（合法服务端配置快照）
   * @param rules F-11 审批规则配置快照（含非空 rulesVersion；缺失即拒绝，
   *     本边界不伪造缺省规则）
   * @param sizeBounds 估计器确定性上界输入（必须显式给出，未提供上界用
   *     {@link ExportSizeEstimator#noBounds()}；null 即拒绝，不从 limit 推导）
   */
  public record CallerFacts(
      Long tenantId,
      String owner,
      Long scheduleId,
      long declaredQuestionVersion,
      QuestionFacts question,
      String requestKey,
      Spec spec,
      List<Field> metadata,
      Boolean exportRequestPermitted,
      FieldExportProfile fieldProfile,
      String policyStamp,
      ScopeCategory scopeCategory,
      Boolean sourceHttp,
      Boolean completeHttpPagination,
      ExportFormat format,
      long requestedMaxRows,
      long requestedMaxBytes,
      ExecutionLimits currentExecutionLimits,
      ApprovalRuleConfig rules,
      ExportSizeEstimator.Bounds sizeBounds) {

    /** F-3/F-4 服务端题面身份事实（来自已加载并版本核对的 question 视图）。 */
    public record QuestionFacts(long questionId, long questionVersion, long datasetId) {}
  }

  /** 受控拒绝原因（缺失/省略/事实错配；消息只含类别，不含输入值）。 */
  public enum Rejection {
    TENANT_MISSING("tenantId 缺失：已验证租户事实为装配必需来源"),
    OWNER_MISSING("owner 缺失或空白：主体身份为装配必需来源"),
    REQUEST_KEY_MISSING("requestKey 缺失或空白：请求键为装配必需来源"),
    QUESTION_FACTS_MISSING("question 缺失：服务端题面事实为装配必需来源"),
    SPEC_MISSING("spec 缺失：真实导出 Spec 为装配必需来源"),
    METADATA_MISSING("metadata 缺失或含 null 条目：显式字段元数据为装配必需来源"),
    PERMISSION_FACT_OMITTED("exportRequestPermitted 被省略：许可事实必须显式给出"),
    FIELD_PROFILE_MISSING("fieldProfile 缺失：字段策略投影为装配必需来源"),
    POLICY_STAMP_MISSING("policyStamp 缺失或空白：字段及脱敏策略戳为装配必需来源"),
    SCOPE_MISSING("scopeCategory 缺失：范围分类为装配必需来源"),
    SOURCE_HTTP_OMITTED("sourceHttp 被省略：源分类事实必须显式给出，不得缺省"),
    COMPLETE_HTTP_PAGINATION_OMITTED("completeHttpPagination 被省略：完整分页事实必须显式给出，不得缺省"),
    FORMAT_MISSING("format 缺失：导出格式为装配必需来源"),
    LIMITS_MISSING("currentExecutionLimits 缺失：当前执行上限为装配必需来源"),
    RULES_MISSING("rules 缺失：审批规则配置快照为装配必需来源，不伪造缺省规则"),
    BOUNDS_MISSING("sizeBounds 被省略：估计上界输入必须显式给出（未提供用 noBounds()），不从 limit 或页计数推导"),
    SPEC_STRUCTURE_MISSING("Spec 嵌套必需结构缺失（含 null 容器、null 条目或内部必需值缺失）：拒绝装配，不静默当作空集合或默认值"),
    QUESTION_VERSION_MISMATCH("请求声明版本与题面当前版本不一致：拒绝装配，不采纳声明值为事实"),
    DATASET_ID_MISMATCH("题面 datasetId 与 Spec.datasetId 不一致：F-4 与 F-5 指向不同数据集，拒绝静默挑选"),
    SCOPE_IDENTITY_MISMATCH("计划身份与范围分类矛盾：scheduleId 在场性必须与 SCHEDULED_ON_BEHALF 一致"),
    PAGINATION_FACT_MISMATCH("非 HTTP 源声称具备完整 HTTP 分页协议：事实错配，拒绝装配");

    private final String controlledMessage;

    Rejection(String controlledMessage) {
      this.controlledMessage = controlledMessage;
    }

    /** 受控拒绝消息（固定类别文案，不携带任何输入值或敏感原文）。 */
    public String controlledMessage() {
      return controlledMessage;
    }
  }

  /** 装配结果：成功产出可适配 Request，或受控拒绝（受理层按 REJECT 语义处理）。 */
  public sealed interface Outcome {

    /**
     * 装配成功：完整、防御复制后的适配输入；可直接交
     * {@link ExportApprovalFactsAdapter#adapt} 产出 POLICY/FINGERPRINT 双模型。
     */
    record Assembled(ExportApprovalFactsAdapter.Request request) implements Outcome {
      public Assembled {
        Objects.requireNonNull(request, "request");
      }
    }

    /** 装配拒绝：来源缺失/省略/事实错配；reason 为受控原因。 */
    record Rejected(Rejection reason) implements Outcome {
      public Rejected {
        Objects.requireNonNull(reason, "reason");
      }
    }
  }

  /**
   * 把已验证调用方事实装配为 {@link ExportApprovalFactsAdapter.Request}。
   * 任一必需来源缺失/空白/被省略，Spec 嵌套必需结构缺失（definition/stamp/
   * context/容器/条目/内部必需值/版本表键值），或版本/范围/分页事实不一致，
   * 均以 {@link Outcome.Rejected} 受控拒绝；成功装配对 metadata 与 Spec 树取得
   * 深层所有权。本方法为纯函数，同一输入必得同一结果。
   */
  public static Outcome assemble(CallerFacts facts) {
    Objects.requireNonNull(facts, "callerFacts 缺失：已验证调用方事实为装配必需输入");

    // ---- 来源在场校验（无缺省放行；文本事实含严格 UTF-8 纪律） ----
    if (facts.tenantId() == null) return new Outcome.Rejected(Rejection.TENANT_MISSING);
    if (missingText(facts.owner())) return new Outcome.Rejected(Rejection.OWNER_MISSING);
    if (missingText(facts.requestKey())) return new Outcome.Rejected(Rejection.REQUEST_KEY_MISSING);
    if (facts.question() == null) return new Outcome.Rejected(Rejection.QUESTION_FACTS_MISSING);
    if (facts.spec() == null) return new Outcome.Rejected(Rejection.SPEC_MISSING);
    if (missingMetadata(facts.metadata())) return new Outcome.Rejected(Rejection.METADATA_MISSING);
    if (facts.exportRequestPermitted() == null)
      return new Outcome.Rejected(Rejection.PERMISSION_FACT_OMITTED);
    if (facts.fieldProfile() == null) return new Outcome.Rejected(Rejection.FIELD_PROFILE_MISSING);
    if (missingText(facts.policyStamp())) return new Outcome.Rejected(Rejection.POLICY_STAMP_MISSING);
    if (facts.scopeCategory() == null) return new Outcome.Rejected(Rejection.SCOPE_MISSING);
    if (facts.sourceHttp() == null) return new Outcome.Rejected(Rejection.SOURCE_HTTP_OMITTED);
    if (facts.completeHttpPagination() == null)
      return new Outcome.Rejected(Rejection.COMPLETE_HTTP_PAGINATION_OMITTED);
    if (facts.format() == null) return new Outcome.Rejected(Rejection.FORMAT_MISSING);
    if (facts.currentExecutionLimits() == null) return new Outcome.Rejected(Rejection.LIMITS_MISSING);
    if (facts.rules() == null) return new Outcome.Rejected(Rejection.RULES_MISSING);
    if (facts.sizeBounds() == null) return new Outcome.Rejected(Rejection.BOUNDS_MISSING);

    // ---- Spec 嵌套结构校验（NESTED-MISSING-01：统一受控拒绝，
    // 不以未分类异常表达缺失，也不静默装配不完整 Request） ----
    if (specStructureMissing(facts.spec()))
      return new Outcome.Rejected(Rejection.SPEC_STRUCTURE_MISSING);

    // ---- 事实一致性校验（不一致即拒绝，不静默挑选、不采纳声明值） ----
    if (facts.declaredQuestionVersion() != facts.question().questionVersion())
      return new Outcome.Rejected(Rejection.QUESTION_VERSION_MISMATCH);
    if (facts.question().datasetId() != facts.spec().datasetId())
      return new Outcome.Rejected(Rejection.DATASET_ID_MISMATCH);
    if ((facts.scheduleId() != null) != (facts.scopeCategory() == ScopeCategory.SCHEDULED_ON_BEHALF))
      return new Outcome.Rejected(Rejection.SCOPE_IDENTITY_MISMATCH);
    if (!facts.sourceHttp() && facts.completeHttpPagination())
      return new Outcome.Rejected(Rejection.PAGINATION_FACT_MISMATCH);

    // ---- 槽位映射：F-1..F-11 全部显式来自调用方事实，无推导无缺省 ----
    // F-3 查询版本事实取题面服务端值（声明版本仅参与一致性检查，已通过）；
    // sourceHttp/completeHttpPagination 原样透传，不得改写。
    ExportApprovalFactsAdapter.Request request =
        new ExportApprovalFactsAdapter.Request(
            facts.tenantId(),
            facts.owner(),
            facts.scheduleId(),
            facts.question().questionId(),
            facts.question().questionVersion(),
            facts.requestKey(),
            defensiveSpec(facts.spec()),
            facts.metadata(),
            facts.exportRequestPermitted(),
            facts.fieldProfile(),
            facts.policyStamp(),
            facts.scopeCategory(),
            facts.sourceHttp(),
            facts.completeHttpPagination(),
            facts.format(),
            facts.requestedMaxRows(),
            facts.requestedMaxBytes(),
            facts.currentExecutionLimits(),
            facts.rules(),
            facts.sizeBounds());
    return new Outcome.Assembled(request);
  }

  // ---- 输入纪律 ----

  /** 缺失/空白/孤立代理项均为来源缺失（复用已接受严格 UTF-8 纪律）。 */
  private static boolean missingText(String value) {
    if (value == null || value.isBlank()) return true;
    ApprovalCanonicalEncoder.strictUtf8(value);
    return false;
  }

  private static boolean missingMetadata(List<Field> metadata) {
    if (metadata == null) return true;
    for (Field field : metadata) {
      if (field == null) return true;
    }
    return false;
  }

  // ---- Spec 嵌套结构验证器（NESTED-MISSING-01：只返回分类结果，
  // 不回显子字段名或输入值；在防御复制前运行，故复制内断言仅为不可达不变量） ----

  /**
   * Spec 嵌套必需结构缺失判定：覆盖 definition/stamp/context 缺失、
   * fields/filters/sort/versions/groups/metrics 为 null 容器或含 null 条目、
   * 投影/过滤/排序/分组字段名文本（null 或空白）缺失、过滤操作符缺失、
   * 指标缺操作、非 {@code COUNT_ROWS} 指标 {@code field} 为 null 或空白、
   * 版本表含 null 键/值。合法空集合（空 filters/sort/groups、显式空
   * versions）与合法无聚合（aggregation=null）不视为缺失；{@code COUNT_ROWS}
   * 指标的 null/空串/空白 {@code field} 不视为缺失（保持下游归一语义）；
   * {@code Context} 内部槽位按契约可空（如 channelKey），仅 Context 本身
   * 为必需。
   */
  private static boolean specStructureMissing(Spec spec) {
    PreviewRequest definition = spec.definition();
    if (definition == null) return true;
    if (definition.context() == null) return true;
    if (fieldsStructureMissing(definition.fields())) return true;
    if (filtersStructureMissing(definition.filters())) return true;
    if (definition.filterGroup() != null && filtersStructureMissing(definition.filterGroup().leaves())) return true;
    if (sortsStructureMissing(definition.sort())) return true;
    if (aggregationStructureMissing(definition.aggregation())) return true;
    ExecutionStamp stamp = spec.stamp();
    if (stamp == null) return true;
    return versionsStructureMissing(stamp.versions());
  }

  /** 投影字段名：null 容器、null 条目或空白字段名均为缺失（不静默当空集合/默认值）。 */
  private static boolean fieldsStructureMissing(List<String> fields) {
    if (fields == null) return true;
    for (String field : fields) {
      if (field == null || field.isBlank()) return true;
    }
    return false;
  }

  private static boolean filtersStructureMissing(List<Filter> filters) {
    if (filters == null) return true;
    for (Filter filter : filters) {
      if (filter == null) return true;
      if (filter.field() == null || filter.field().isBlank()) return true;
      if (filter.operator() == null) return true;
    }
    return false;
  }

  private static boolean sortsStructureMissing(List<Sort> sorts) {
    if (sorts == null) return true;
    for (Sort sort : sorts) {
      if (sort == null) return true;
      if (sort.field() == null || sort.field().isBlank()) return true;
    }
    return false;
  }

  private static boolean aggregationStructureMissing(Aggregation aggregation) {
    if (aggregation == null) return false;
    List<String> groups = aggregation.groups();
    if (groups == null) return true;
    for (String group : groups) {
      if (group == null || group.isBlank()) return true;
    }
    for (var bucket : aggregation.timeBuckets().entrySet()) {
      if (bucket.getKey() == null || bucket.getKey().isBlank() || bucket.getValue() == null) return true;
    }
    List<Aggregation.Metric> metrics = aggregation.metrics();
    if (metrics == null) return true;
    for (Aggregation.Metric metric : metrics) {
      if (metric == null || metric.operation() == null) return true;
      // 非 COUNT_ROWS 指标的 field 为内部必需文本：null 或空白即缺失。
      // COUNT_ROWS 的 null/空串/空白 field 保持合法（下游归一为 null），
      // 其非空白 field 属语义非法值而非结构缺失，仍由下游既有异常契约处理。
      if (metric.operation() != Aggregation.Operation.COUNT_ROWS
          && (metric.field() == null || metric.field().isBlank())) return true;
    }
    return false;
  }

  private static boolean versionsStructureMissing(Map<String, Long> versions) {
    if (versions == null) return true;
    for (Map.Entry<String, Long> version : versions.entrySet()) {
      if (version.getKey() == null || version.getValue() == null) return true;
    }
    return false;
  }

  // ---- Spec 深层防御复制（结构复制，非规范化；规范化真源仍为快照工厂）。
  // 运行于 specStructureMissing 之后，以下 requireNonNull 均为不可达内部不变量，
  // 正常路径不会触发——嵌套缺失已在 assemble 边界受控拒绝。 ----

  private static Spec defensiveSpec(Spec spec) {
    PreviewRequest definition =
        Objects.requireNonNull(spec.definition(), "definition 缺失：导出查询定义为必需事实");
    ExecutionStamp stamp =
        Objects.requireNonNull(spec.stamp(), "stamp 缺失：执行戳为必需事实");
    Aggregation aggregation = defensiveAggregation(definition.aggregation());
    PreviewRequest definitionCopy =
        new PreviewRequest(
            definition.context(),
            copyList(definition.fields(), "spec.fields"),
            copyFilters(definition.filters()),
            copyList(definition.sort(), "spec.sort"),
            definition.limit(),
            aggregation,
            definition.filterGroup() == null ? null : definition.filterGroup().mapFilters(ExportApprovalAdmissionFactSource::copyFilter));
    ExecutionStamp stampCopy =
        new ExecutionStamp(
            stamp.datasetId(),
            stamp.routeId(),
            stamp.bindingId(),
            stamp.connectionId(),
            copyVersions(stamp.versions()));
    return new Spec(spec.datasetId(), definitionCopy, stampCopy, spec.relativeTimeBounds());
  }

  private static Aggregation defensiveAggregation(Aggregation aggregation) {
    if (aggregation == null) return null;
    return new Aggregation(
        copyList(aggregation.groups(), "aggregation.groups"),
        copyList(aggregation.metrics(), "aggregation.metrics"),
        aggregation.timeBuckets());
  }

  /**
   * IN 候选值列表复制一层（经工厂准入的合法值为不可变标量或标量列表），
   * 保留 null 候选以维持下游受控拒绝行为不变；标量值本身不可变，原样引用。
   */
  private static List<Filter> copyFilters(List<Filter> filters) {
    return filters.stream().map(ExportApprovalAdmissionFactSource::copyFilter).toList();
  }

  private static Filter copyFilter(Filter filter) {
    Objects.requireNonNull(filter, "spec.filters 含 null 条目：过滤项为必需结构");
    Object value = filter.value();
    if (value instanceof List<?> candidates) value = new ArrayList<>(candidates);
    return filter.withValue(value);
  }

  private static Map<String, Long> copyVersions(Map<String, Long> versions) {
    Objects.requireNonNull(versions, "versions 缺失：执行戳完整版本结构为必需事实");
    return Map.copyOf(versions);
  }

  private static <T> List<T> copyList(List<T> list, String role) {
    Objects.requireNonNull(list, role + " 缺失：结构为必需事实");
    List<T> copy = new ArrayList<>(list.size());
    for (T item : list) {
      Objects.requireNonNull(item, role + " 含 null 条目");
      copy.add(item);
    }
    return List.copyOf(copy);
  }
}
