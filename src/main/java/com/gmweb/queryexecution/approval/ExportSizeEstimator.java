package com.gmweb.queryexecution.approval;

import java.util.Objects;

/**
 * 确定性规模估计输入映射（R5 §2.3 C-5；H20-EXPORT-APPROVAL-FACTS-ADAPTER / R1）。
 *
 * <p>纯函数、无状态：只消费调用方显式提供的确定性元数据（已构造的 F-5 规范查询
 * 与已提供的上界事实），不读 SecurityContext、数据库、文件、网络、时钟或全局
 * 可变配置，不执行任何真实数据扫描。同一输入必得同一结果。
 *
 * <p>行估计规则（仅三类合法输出）：
 * <ol>
 *   <li>HTTP 源聚合（H20-FACTS-ADAPTER-HTTP-AGGREGATION-01 修复契约）→
 *       {@link SizeEstimate.Unknown UNKNOWN}：聚合查询仅数据库类源可执行，
 *       HTTP 源连续读取显式拒绝聚合；聚合形态在 HTTP 连续读取模型下不可执行，
 *       不存在任何确定性规模事实。因此 sourceHttp=true 且查询含聚合时，
 *       无论空分组（不可给 EXACT(1)，那是数据库源 SQL 全集聚合的结构确定性）
 *       还是有分组（不可给 UPPER_BOUND），行估计一律 UNKNOWN，由已接受判定器
 *       落入保守 REQUIRED；分组基数上界与固定 TOP-N 对该形态一律不消费、
 *       不跨形态借用。</li>
 *   <li>非 HTTP 源无分组聚合（全集聚合）→ {@link SizeEstimate.Exact EXACT(1)}：
 *       SQL 全集聚合恒返回单行（含空匹配集），这是定义自带的结构确定性，
 *       与数据内容无关。</li>
 *   <li>非 HTTP 源有分组聚合 → 仅当已提供分组基数确定性上界（有界聚合事实）
 *       才给 {@link SizeEstimate.UpperBound UPPER_BOUND(上界)}；分组行数由数据中
 *       distinct 分组值个数决定，无上界即 {@link SizeEstimate.Unknown UNKNOWN}。</li>
 *   <li>无聚合（明细读取，含 HTTP 源）→ 仅当已提供服务端确认的固定 TOP-N
 *       读取上界才给 UPPER_BOUND(n)；本系统完整导出是全量连续读取，
 *       无 TOP-N 事实即 UNKNOWN。HTTP 非聚合明细读取不因源分类被误拒，
 *       仍按明细形态消费 TOP-N 事实。</li>
 * </ol>
 *
 * <p>字节估计恒为 UNKNOWN：行宽由每行实际数据值决定，当前不存在任何确定性
 * 行宽元数据；本估计器不做 行数&times;估算行宽 的乘法——该乘法既制造伪确定性
 * 又引入溢出路径。无算术运算，天然无溢出。
 *
 * <p>首屏/当前页反例：定义中的 {@code limit} 是预览页上限，完整导出读取不受
 * 它约束（连续读取流按执行上限而非定义 limit 终止），本估计器不把
 * {@code CanonicalQuery.limit()} 或任何已观测页行数当作总量上界；不存在任何
 * "观测行数"输入槽位，页计数无处冒充总量。
 *
 * <p>上界纪律：上界仅在与其适用的查询形态匹配时被消费（分组基数上界只用于
 * 非源受限的有分组聚合，固定 TOP-N 只用于无聚合明细读取）；形态不匹配或
 * 源分类使形态不可执行（HTTP 聚合）的上界一律忽略，不跨形态借用、不做 min
 * 组合。负数或零上界是非法服务端事实，构造即拒绝；未提供（null）走 UNKNOWN
 * 保守语义，由已接受判定器落入 REQUIRED，绝不缺省放行。
 */
public final class ExportSizeEstimator {

  private ExportSizeEstimator() {}

  /**
   * 估计结果：行与字节各自独立三值，均为不可变 {@link SizeEstimate}。
   *
   * @param rows 行规模估计
   * @param bytes 字节规模估计（当前恒为 UNKNOWN，见类说明）
   */
  public record Estimate(SizeEstimate rows, SizeEstimate bytes) {
    public Estimate {
      Objects.requireNonNull(rows, "rows");
      Objects.requireNonNull(bytes, "bytes");
    }
  }

  /**
   * 估计器确定性元数据输入（不可变事实对象；null 槽位 = 未提供该确定性事实，
   * 不得由本估计器猜测或从数据推导）。
   *
   * @param groupCardinalityUpperBound 有界聚合事实：服务端已提供的分组基数
   *     确定性上界；null = 未提供（分组行数数据依赖 → UNKNOWN）。
   *     仅对有分组聚合的查询形态生效。
   * @param fixedTopN 固定 TOP-N 事实：服务端已确认本次读取为固定 TOP-N 模式
   *     时的行数上界；null = 未提供（完整导出为全量读取 → UNKNOWN）。
   *     仅对无聚合的明细查询形态生效。
   */
  public record Bounds(Long groupCardinalityUpperBound, Long fixedTopN) {
    public Bounds {
      requirePositiveBound(groupCardinalityUpperBound, "groupCardinalityUpperBound");
      requirePositiveBound(fixedTopN, "fixedTopN");
    }

    private static void requirePositiveBound(Long value, String name) {
      if (value != null && value <= 0)
        throw new IllegalArgumentException(name + " 必须为正整数：负数或零不是合法上界");
    }
  }

  /** 未提供任何确定性上界的空输入（全部形态走 UNKNOWN 保守语义）。 */
  public static Bounds noBounds() {
    return new Bounds(null, null);
  }

  /**
   * 对已构造的 F-5 规范查询做确定性规模估计。
   *
   * <p>sourceHttp 为必需显式布尔事实（无省略形态）：本估计器不提供不含
   * sourceHttp 的重载，调用方不得因忽略该事实而绕过 HTTP 聚合契约。
   *
   * @param query 已接受的规范查询事实（结构不可变；本方法只读其聚合形态，
   *     不读取 limit 作为上界，不触碰过滤值/范围值内容）
   * @param bounds 已提供的确定性上界事实；null 视为未提供任何上界
   * @param sourceHttp 数据源是否 HTTP 类源（服务端已验证事实）；true 且查询
   *     含聚合时行估计一律 UNKNOWN（HTTP 连续读取显式拒绝聚合，见类说明第 1 条）
   * @return 不可变估计结果（行/字节各自三值）
   */
  public static Estimate estimate(
      ApprovalFactSnapshot.CanonicalQuery query, Bounds bounds, boolean sourceHttp) {
    Objects.requireNonNull(query, "query 缺失：F-5 查询事实为估计必需输入");
    Bounds effective = bounds != null ? bounds : noBounds();
    SizeEstimate rows;
    if (sourceHttp && query.aggregation() != null) {
      // HTTP 源聚合：连续读取显式拒绝聚合，形态不可执行即无确定性规模事实；
      // 空分组不得借用数据库源 SQL 的 EXACT(1)，有分组不得借用基数上界，
      // 任何 Bounds 一律不消费，走 UNKNOWN 保守语义（判定器 REQUIRED）。
      rows = SizeEstimate.unknown();
    } else if (query.aggregation() != null) {
      if (query.aggregation().groups().isEmpty()) {
        // 非聚合受限源（数据库类）全集聚合：结构确定性单行，空集仍单行。
        rows = SizeEstimate.exact(1);
      } else if (effective.groupCardinalityUpperBound() != null) {
        // 非聚合受限源有界聚合：仅消费与形态匹配的分组基数上界。
        rows = SizeEstimate.upperBound(effective.groupCardinalityUpperBound());
      } else {
        rows = SizeEstimate.unknown();
      }
    } else if (effective.fixedTopN() != null) {
      // 无聚合明细读取：仅消费与形态匹配的固定 TOP-N 事实。
      rows = SizeEstimate.upperBound(effective.fixedTopN());
    } else {
      // 全量连续读取且无确定性上界：UNKNOWN，由判定器保守 REQUIRED。
      rows = SizeEstimate.unknown();
    }
    return new Estimate(rows, SizeEstimate.unknown());
  }
}
