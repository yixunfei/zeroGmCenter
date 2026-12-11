package com.gmweb.datasource;

/** Real reference counts shown before deletion; any non-zero value blocks removal server-side. */
public record ConnectionReferences(long datasets, long bindings, long routes, long zones, long environments) {
  public boolean hasAny() {
    return datasets > 0 || bindings > 0 || routes > 0 || zones > 0 || environments > 0;
  }

  public String summary() {
    StringBuilder text = new StringBuilder();
    append(text, "数据集", datasets);
    append(text, "数据集绑定", bindings);
    append(text, "路由", routes);
    append(text, "区服", zones);
    append(text, "环境", environments);
    return text.length() == 0 ? "无引用" : text.toString();
  }

  private static void append(StringBuilder text, String label, long count) {
    if (count <= 0) return;
    if (text.length() > 0) text.append("、");
    text.append(label).append(' ').append(count);
  }
}
