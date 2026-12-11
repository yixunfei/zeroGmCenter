package com.gmweb.queryexecution.approval;

/**
 * 字段 EXPORT 维度的最小事实投影（R5 §2.1–2.2）。
 *
 * <p>不是完整字段权限模型；只承载本片消费的三个判定事实。真实字段链采集
 * （投影/过滤/排序/聚合逐字段决策）由后续受理方完成并折叠为本投影。
 */
public enum FieldExportProfile {
  /** 全部涉及字段 EXPORT 允许且无脱敏、无敏感类别命中。 */
  CLEAN,
  /** 至少一个字段 EXPORT 决策为"允许但带脱敏"或被策略标记敏感类别。 */
  SENSITIVE_OR_MASKED,
  /** 至少一个字段 EXPORT 拒绝。 */
  DENIED
}
