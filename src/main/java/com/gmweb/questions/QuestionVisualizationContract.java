package com.gmweb.questions;

import com.gmweb.datasource.Aggregation;
import com.gmweb.questions.QuestionContract.Visualization;
import java.util.regex.Pattern;

/**
 * Server-side contract for a question's visualization settings. A persisted view must stay
 * consistent with the question's current aggregation definition, otherwise an invalid setting
 * would be stored behind a success response and surface as divergent behavior across clients.
 *
 * <p>The aggregate column contract is the source of truth: group columns are named after
 * {@link Aggregation#groups()} entries and metric columns after {@link Aggregation#alias(int)}.
 * Unknown groups, non-alias metrics and out-of-range indices are rejected rather than silently
 * ignored; questions without an aggregation may only keep a plain table view.
 */
public final class QuestionVisualizationContract {
  private QuestionVisualizationContract() {}

  private static final Pattern METRIC_ALIAS = Pattern.compile("__gm_metric_(\\d+)");

  public static void validate(Aggregation aggregation, Visualization form) {
    boolean aggregated = aggregation != null && !aggregation.metrics().isEmpty();
    if (!aggregated) {
      if (!"table".equals(form.view()) || form.group() != null || form.metric() != null)
        throw new IllegalArgumentException("非聚合查询仅支持表格视图，不能保存图表设置或字段选择");
      return;
    }
    if ("bar".equals(form.view()) || "line".equals(form.view())) {
      if (form.group() == null || form.group().isBlank() || form.metric() == null || form.metric().isBlank())
        throw new IllegalArgumentException("图表视图需要选择分组轴与数值指标");
    }
    if (form.group() != null && !aggregation.groups().contains(form.group()))
      throw new IllegalArgumentException("分组字段不在当前聚合定义中，请重新选择");
    if (form.metric() != null) {
      var matcher = METRIC_ALIAS.matcher(form.metric());
      if (!matcher.matches()) throw new IllegalArgumentException("指标必须是当前聚合的指标列（__gm_metric_N）");
      int index = Integer.parseInt(matcher.group(1));
      if (index >= aggregation.metrics().size())
        throw new IllegalArgumentException("指标索引超出当前聚合定义的指标数量，请重新选择");
    }
  }
}
