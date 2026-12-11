package com.gmweb.queryexecution.approval.query;

import com.gmweb.queryexecution.approval.ExportFormat;
import java.util.ArrayList;
import java.util.List;

/**
 * 审批事实完整性投影（R3 §1.1.2、§3.5）。
 *
 * <p>{@code complete} 只由五个可展示列是否非空决定：{@code approval_fingerprint}、
 * {@code approval_rules_version}、{@code format}、{@code allowed_max_rows}、
 * {@code allowed_max_bytes}；不比较 rules 是否当前、不重估预算、不看 summary。
 * {@code warnings} 按 RULES_VERSION_MISSING → BUDGET_MISSING → FORMAT_MISSING 固定顺序各产生一项。
 *
 * <p>{@code format} 的缺失性必须按存储列是否为 SQL NULL 判断。未知但非 null 的历史值仍是
 * 已存储事实，不得经枚举安全解析降为 null 后误报 {@code FORMAT_MISSING}；需要展示/解析能力
 * 的调用方自行在投影之外处理未知值。
 */
public record FactsCompleteness(boolean complete, List<FactsWarning> warnings) {

  public FactsCompleteness {
    warnings = List.copyOf(warnings);
  }

  /** 原始存储列快照：{@code format} 仅以 null 表示 SQL NULL，未知非 null 值算作存在。 */
  public static FactsCompleteness ofColumns(
      String fingerprint,
      String rulesVersion,
      String format,
      Long allowedMaxRows,
      Long allowedMaxBytes) {
    boolean complete =
        fingerprint != null
            && rulesVersion != null
            && format != null
            && allowedMaxRows != null
            && allowedMaxBytes != null;
    List<FactsWarning> warnings = new ArrayList<>(3);
    if (rulesVersion == null) warnings.add(FactsWarning.RULES_VERSION_MISSING);
    if (allowedMaxRows == null || allowedMaxBytes == null) warnings.add(FactsWarning.BUDGET_MISSING);
    if (format == null) warnings.add(FactsWarning.FORMAT_MISSING);
    return new FactsCompleteness(complete, warnings);
  }

  /** 已解析枚举的便利入口；{@code format} 为 null 仍表示列缺失。 */
  public static FactsCompleteness of(
      String fingerprint,
      String rulesVersion,
      ExportFormat format,
      Long allowedMaxRows,
      Long allowedMaxBytes) {
    return ofColumns(
        fingerprint,
        rulesVersion,
        format == null ? null : format.name(),
        allowedMaxRows,
        allowedMaxBytes);
  }
}
