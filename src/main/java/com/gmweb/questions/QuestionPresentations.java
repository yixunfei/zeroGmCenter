package com.gmweb.questions;

import com.gmweb.datasource.Aggregation;
import com.gmweb.questions.QuestionContract.Presentation;
import com.gmweb.questions.QuestionContract.MetricFormat;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.RoutingJson;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

final class QuestionPresentations {
  static final Presentation EMPTY = new Presentation(List.of(), Map.of());

  private QuestionPresentations() {}

  static Presentation read(DatasetQuestion question, RoutingJson json) {
    return question.getPresentationJson() == null ? EMPTY : json.read(question.getPresentationJson(), Presentation.class);
  }

  static Presentation validate(Presentation input, PreviewRequest request) {
    if (input == null) return EMPTY;
    if (new HashSet<>(input.runParameters()).size() != input.runParameters().size())
      throw new IllegalArgumentException("运行参数字段不能重复");
    PageQueryFilters.requireBindable(request, input.runParameters());
    var aliases = IntStream.range(0, metrics(request).size()).mapToObj(Aggregation::alias).toList();
    Map<String, String> labels = new LinkedHashMap<>();
    input.metricLabels().forEach((alias, value) -> {
      if (!aliases.contains(alias)) throw new IllegalArgumentException("显示名必须对应当前聚合指标");
      String label = displayText(value, 80, "指标显示名");
      if (label != null) labels.put(alias, label);
    });
    Map<String, MetricFormat> formats = new LinkedHashMap<>();
    input.metricFormats().forEach((alias, format) -> {
      if (!aliases.contains(alias) || format == null) throw new IllegalArgumentException("指标格式必须对应当前聚合指标");
      var unit = displayText(format.unit(), 24, "指标单位");
      var digits = format.fractionDigits();
      if (digits != null && (digits < 0 || digits > 8))
        throw new IllegalArgumentException("显示小数位应为 0 至 8");
      if (unit != null || digits != null) formats.put(alias, new MetricFormat(unit, digits));
    });
    return new Presentation(List.copyOf(input.runParameters()), Map.copyOf(labels),
        displayText(input.title(), 100, "结果标题"), Map.copyOf(formats));
  }

  private static String displayText(String value, int max, String field) {
    if (value == null) return null;
    if (value.length() > max || value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException(field + "最多 " + max + " 字，且不能包含控制字符");
    return value.isBlank() ? null : value.strip();
  }

  /** Old clients may omit presentation when updating a definition. Keep only settings still applicable. */
  static Presentation retain(Presentation existing, PreviewRequest oldRequest, PreviewRequest request) {
    List<Aggregation.Metric> before = metrics(oldRequest), after = metrics(request);
    Map<String, String> labels = new LinkedHashMap<>();
    Map<String, MetricFormat> formats = new LinkedHashMap<>();
    for (int index = 0; index < Math.min(before.size(), after.size()); index++) {
      String alias = Aggregation.alias(index);
      if (!before.get(index).equals(after.get(index))) continue;
      if (existing.metricLabels().containsKey(alias)) labels.put(alias, existing.metricLabels().get(alias));
      if (existing.metricFormats().containsKey(alias)) formats.put(alias, existing.metricFormats().get(alias));
    }
    return new Presentation(existing.runParameters().stream().filter(key -> PageQueryFilters.bindable(request, key)).toList(),
        Map.copyOf(labels), existing.title(), Map.copyOf(formats));
  }

  private static List<Aggregation.Metric> metrics(PreviewRequest request) {
    return request.aggregation() == null ? List.of() : request.aggregation().metrics();
  }
}
