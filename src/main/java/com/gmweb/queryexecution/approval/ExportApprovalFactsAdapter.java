package com.gmweb.queryexecution.approval;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.ExecutionLimits;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 服务端事实适配边界（R5 §2、§3、§9.1、§10.1；H20-EXPORT-APPROVAL-FACTS-ADAPTER / R1）：
 * 把调用方显式提供的服务端事实（权限、字段策略、主体/数据范围、格式可执行性、
 * 完整分页能力、规则版本、当前执行上限、查询快照与请求预算）一次性构造成
 * POLICY 已接受模型 {@link ApprovalFacts} 与 QUERY-SNAPSHOT/FINGERPRINT 已接受
 * 模型 {@link ApprovalFactSnapshot} 可消费的不可变事实输入。
 *
 * <p>显式供给纪律：全部服务端事实必须经 {@link Request} 规范构造器显式给出，
 * 不提供可省略组装 Builder，没有任何缺省值——缺失任一必需事实（null/空白/
 * 非法上限）在构造或适配时受控拒绝，不存在缺省放行路径。布尔事实（export:request
 * 许可、HTTP 源、完整分页）没有省略形态，调用方必须显式声明；本适配器不重查
 * 事实的采集过程，采集与来源可信性由受理层在构造前负责，本边界只保证：
 * 不显式给出就绝不进入判定输入。
 *
 * <p>复用真源，不复制第二套算法：F-5 查询事实经已验收
 * {@link ApprovalQuerySnapshotFactory}（QuerySafety 真源、规范编码、UTF-8 纪律、
 * 深层防御复制）；F-8 冻结预算经已验收 {@link ApprovalBudgetNormalizer} 四步
 * 归一化；估计经 {@link ExportSizeEstimator} 只消费确定性元数据与显式源分类
 * 事实（H20-FACTS-ADAPTER-HTTP-AGGREGATION-01 修复：sourceHttp 必须显式传入
 * 估计器，HTTP 源聚合一律保守 UNKNOWN，不借任何 Bounds）。指纹计算仍由
 * 已验收 {@link ApprovalFingerprintCalculator} 在消费侧执行，本适配器不产生指纹。
 *
 * <p>可追溯性：同一 {@link Request} 产出的判定预算（判定器对非 REJECT 结果
 * 携带的预算）与快照 F-8 预算由同一归一化算法、同一输入计算，二者必然一致；
 * {@code Adapted} 同时持有两模型，构成单一可追溯事实工件。
 *
 * <p>边界：无 IO、无 Spring 注册、无时钟/SecurityContext/数据库/文件/网络/
 * 全局可变配置访问；不接入 Controller/Store/Runner/Worker/Writer/Repository；
 * 不执行真实扫描，不做 SQL/迁移、审批 API、持久化、CAS、三入口事务、下载或 UI。
 */
public final class ExportApprovalFactsAdapter {

  private ExportApprovalFactsAdapter() {}

  /**
   * 适配输入：全部必需服务端事实的显式、不可变集合（构造即校验并防御复制）。
   *
   * <p>F-4 datasetId 不单独收取：真源为 {@code spec.datasetId()}，其与执行戳
   * datasetId 的一致性由查询快照工厂强制（不一致即拒绝），避免第二事实来源。
   *
   * @param tenantId F-1 租户
   * @param owner F-2 主体（手动与计划均必填，非空非空白）
   * @param scheduleId F-2 可选计划身份；手动无计划为 null（合法可选）
   * @param questionId F-3 查询 ID
   * @param questionVersion F-3 查询版本
   * @param requestKey F-10 请求键（非空非空白）
   * @param spec 真实导出 Spec（查询定义与执行戳为必需事实；由快照工厂校验）
   * @param metadata 显式服务端字段元数据（防御复制；null 条目拒绝）
   * @param exportRequestPermitted 主体是否具备 export:request 许可（服务端已验证事实）
   * @param fieldProfile 服务端已折叠的字段 EXPORT 维度投影（敏感/脱敏/干净/拒绝）
   * @param policyStamp F-6 服务端已计算的字段及脱敏策略戳（非空非空白；本适配器不重算）
   * @param scopeCategory 主体/数据范围分类（服务端事实）
   * @param sourceHttp 数据源是否 HTTP 类源
   * @param completeHttpPagination HTTP 源是否具备已登记完整分页协议
   * @param format F-7 导出格式（可执行性真源为 {@link ExportFormat#executable()}）
   * @param requestedMaxRows 原始请求行上限；0=不指定，负值拒绝
   * @param requestedMaxBytes 原始请求字节上限；0=不指定，负值拒绝
   * @param currentExecutionLimits 当前执行上限（合法服务端配置快照，自校验）
   * @param rules F-11 审批规则配置快照（含非空 rulesVersion）
   * @param sizeBounds 估计器确定性上界输入（必需显式给出；内部槽位 null=未提供）
   */
  public record Request(
      long tenantId,
      String owner,
      Long scheduleId,
      long questionId,
      long questionVersion,
      String requestKey,
      Spec spec,
      List<Field> metadata,
      boolean exportRequestPermitted,
      FieldExportProfile fieldProfile,
      String policyStamp,
      ScopeCategory scopeCategory,
      boolean sourceHttp,
      boolean completeHttpPagination,
      ExportFormat format,
      long requestedMaxRows,
      long requestedMaxBytes,
      ExecutionLimits currentExecutionLimits,
      ApprovalRuleConfig rules,
      ExportSizeEstimator.Bounds sizeBounds) {

    public Request {
      owner = requireText(owner, "owner");
      requestKey = requireText(requestKey, "requestKey");
      policyStamp = requireText(policyStamp, "policyStamp");
      Objects.requireNonNull(spec, "spec 缺失：导出查询快照为必需事实");
      Objects.requireNonNull(fieldProfile, "fieldProfile 缺失：字段策略投影为必需事实");
      Objects.requireNonNull(scopeCategory, "scopeCategory 缺失：范围分类为必需事实");
      Objects.requireNonNull(format, "format 缺失：导出格式为必需事实");
      Objects.requireNonNull(currentExecutionLimits, "currentExecutionLimits 缺失：当前执行上限为必需事实");
      Objects.requireNonNull(rules, "rules 缺失：审批规则配置快照为必需事实");
      Objects.requireNonNull(sizeBounds, "sizeBounds 缺失：估计输入必须显式给出（未提供上界用 Bounds(null,null)）");
      if (requestedMaxRows < 0) throw new IllegalArgumentException("requestedMaxRows 负值输入错误");
      if (requestedMaxBytes < 0) throw new IllegalArgumentException("requestedMaxBytes 负值输入错误");
      metadata = defensiveMetadata(metadata);
      // scheduleId 为合法可选：null = 手动无计划身份
    }
  }

  /**
   * 适配结果。预算归一化被拒绝时无法构造 F-8 冻结预算（快照必需事实），
   * 返回 {@link Rejected}（携带受控原因）；此时不存在可审批事实输入，
   * 受理层应按 REJECT 处理且不产生审批记录，本适配器不代行判定。
   */
  public sealed interface Outcome {

    /**
     * 适配成功：POLICY 与 FINGERPRINT 两消费方的完整事实输入（均不可变、
     * 深层所有权已取得；来源容器事后变化不影响二者）。
     */
    record Adapted(ApprovalFacts facts, ApprovalFactSnapshot snapshot) implements Outcome {
      public Adapted {
        Objects.requireNonNull(facts, "facts");
        Objects.requireNonNull(snapshot, "snapshot");
      }
    }

    /** 预算归一化拒绝：无冻结预算即无快照；reason 为受控归一化拒绝原因。 */
    record Rejected(ApprovalReason reason) implements Outcome {
      public Rejected {
        Objects.requireNonNull(reason, "reason");
      }
    }
  }

  /**
   * 构造两消费方可接受的不可变事实输入。任一必需事实缺失/非法、查询快照
   * 结构非法或预算归一化拒绝均受控拒绝或以 {@link Outcome.Rejected} 返回，
   * 绝不缺省放行。
   */
  public static Outcome adapt(Request request) {
    Objects.requireNonNull(request, "request 缺失：服务端事实为适配必需输入");

    // F-5 查询事实：复用已验收纯适配器（QuerySafety 真源、UTF-8、深层防御复制）。
    ApprovalFactSnapshot.CanonicalQuery query =
        ApprovalQuerySnapshotFactory.create(request.spec(), request.metadata());

    // 确定性估计：只消费已提供的确定性元数据与源分类事实；HTTP 源聚合一律
    // 保守 UNKNOWN（H20-FACTS-ADAPTER-HTTP-AGGREGATION-01），UNKNOWN 走保守
    // REQUIRED 语义。sourceHttp 必须显式传入估计器，不得忽略或省略。
    ExportSizeEstimator.Estimate estimate =
        ExportSizeEstimator.estimate(query, request.sizeBounds(), request.sourceHttp());

    // F-8 冻结预算：复用已验收四步归一化（同一算法同一输入，与判定器内部归一化一致）。
    var normalized =
        ApprovalBudgetNormalizer.normalize(
            request.requestedMaxRows(),
            request.requestedMaxBytes(),
            request.currentExecutionLimits().rows(),
            request.currentExecutionLimits().bytes(),
            request.rules().maxApprovableRows(),
            request.rules().maxApprovableBytes());
    if (normalized instanceof ApprovalBudgetNormalizer.Outcome.Rejected rejected)
      return new Outcome.Rejected(rejected.reason());
    ApprovalBudget budget =
        ((ApprovalBudgetNormalizer.Outcome.Normalized) normalized).budget();

    // POLICY 判定事实输入：全部槽位显式来自 Request 或估计器，无缺省。
    ApprovalFacts facts =
        new ApprovalFacts(
            request.format(),
            request.exportRequestPermitted(),
            request.fieldProfile(),
            request.sourceHttp(),
            request.completeHttpPagination(),
            request.scopeCategory(),
            estimate.rows(),
            estimate.bytes(),
            request.requestedMaxRows(),
            request.requestedMaxBytes(),
            request.currentExecutionLimits().rows(),
            request.currentExecutionLimits().bytes(),
            request.rules());

    // FINGERPRINT 快照事实输入：F-4 datasetId 取自 F-5（Spec/执行戳一致性已由工厂强制）。
    ApprovalFactSnapshot snapshot =
        new ApprovalFactSnapshot(
            request.tenantId(),
            request.owner(),
            request.scheduleId(),
            request.questionId(),
            request.questionVersion(),
            query.datasetId(),
            query,
            request.policyStamp(),
            request.format(),
            budget,
            request.requestKey(),
            request.rules().rulesVersion());
    return new Outcome.Adapted(facts, snapshot);
  }

  // ---- 输入纪律 ----

  private static String requireText(String value, String name) {
    Objects.requireNonNull(value, name + " 缺失：必需事实不可为 null");
    if (value.isBlank()) throw new IllegalArgumentException(name + " 不能为空或空白");
    ApprovalCanonicalEncoder.strictUtf8(value);
    return value;
  }

  private static List<Field> defensiveMetadata(List<Field> metadata) {
    Objects.requireNonNull(metadata, "metadata 缺失：显式字段元数据为必需输入");
    List<Field> copy = new ArrayList<>(metadata.size());
    for (Field field : metadata) {
      Objects.requireNonNull(field, "metadata 含 null 字段条目");
      copy.add(field);
    }
    return List.copyOf(copy);
  }
}
