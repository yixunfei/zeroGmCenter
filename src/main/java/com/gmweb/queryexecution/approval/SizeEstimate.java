package com.gmweb.queryexecution.approval;

/**
 * 审批规模估计（服务端事实，非客户端自报；R5 §2.3 C-5）。
 *
 * <p>UPPER_BOUND 按其数值上界参与阈值比较；UNKNOWN 不伪造 0，判定一律 REQUIRED。
 * 本模块只定义输入边界，估计器的真实接线与确定性上界策略（P-5）属于后续任务卡。
 */
public sealed interface SizeEstimate {

  /** 已知数值的估计（EXACT 或 UPPER_BOUND），按 value() 参与阈值比较。 */
  sealed interface Known extends SizeEstimate {
    long value();
  }

  /** 精确值。 */
  record Exact(long value) implements Known {
    public Exact {
      if (value < 0) throw new IllegalArgumentException("估计值必须为非负整数");
    }
  }

  /** 确定性上界（如有界聚合/固定 TOP-N），按上界值参与比较。 */
  record UpperBound(long value) implements Known {
    public UpperBound {
      if (value < 0) throw new IllegalArgumentException("估计上界必须为非负整数");
    }
  }

  /** 未知规模；禁止缺省放行或以 0 代替。 */
  record Unknown() implements SizeEstimate {}

  static SizeEstimate exact(long value) {
    return new Exact(value);
  }

  static SizeEstimate upperBound(long value) {
    return new UpperBound(value);
  }

  static SizeEstimate unknown() {
    return new Unknown();
  }
}
