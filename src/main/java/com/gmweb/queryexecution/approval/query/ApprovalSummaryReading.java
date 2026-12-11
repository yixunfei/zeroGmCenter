package com.gmweb.queryexecution.approval.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.queryexecution.approval.ApprovalSummary;
import com.gmweb.queryexecution.approval.ApprovalSummaryCodec;

/**
 * 摘要列的四态读取（R3 §3.3 只读点）。
 *
 * <p>{@link SummaryStatus#AVAILABLE} 只能由 {@link ApprovalSummaryCodec#decode} 产生；
 * {@code CORRUPT}/{@code UNSUPPORTED} 的分界在 codec 已经拒绝之后才判定“是否为合法对象 + 未知
 * schema”，因此不构成第二条通过路径，也没有放宽 codec 的严格边界（重复键、缺字段、未知枚举、
 * 超长仍然一律失败）。分类探针自身解析失败时回落到 {@code CORRUPT}。
 */
public record ApprovalSummaryReading(SummaryStatus status, ApprovalSummaryView summary) {

  private static final ObjectMapper PROBE = new ObjectMapper();

  public ApprovalSummaryReading {
    if ((status == SummaryStatus.AVAILABLE) != (summary != null)) {
      throw new IllegalArgumentException("AVAILABLE 必须携带摘要，其余状态不得携带");
    }
  }

  public static ApprovalSummaryReading read(String json) {
    // R3 §3.3：只有 SQL NULL 是 UNAVAILABLE。非 NULL 的空串/空白是已持久化但无法解析的内容，
    // 必须继续走严格 codec 并降级为 CORRUPT，不能被 isBlank() 误报成“没有摘要”。
    if (json == null) {
      return new ApprovalSummaryReading(SummaryStatus.UNAVAILABLE, null);
    }
    if (json.length() > ApprovalSummaryCodec.MAX_LENGTH) {
      return new ApprovalSummaryReading(SummaryStatus.CORRUPT, null);
    }
    ApprovalSummary decoded;
    try {
      decoded = ApprovalSummaryCodec.decode(json);
    } catch (RuntimeException rejected) {
      return new ApprovalSummaryReading(
          unsupportedSchema(json) ? SummaryStatus.UNSUPPORTED : SummaryStatus.CORRUPT, null);
    }
    return new ApprovalSummaryReading(SummaryStatus.AVAILABLE, ApprovalSummaryView.of(decoded));
  }

  /** 只用于区分“未知 schema 的合法对象”，不决定 AVAILABLE，也不复述任何字段值。 */
  private static boolean unsupportedSchema(String json) {
    try {
      JsonNode root = PROBE.readTree(json);
      if (root == null || !root.isObject()) return false;
      JsonNode schema = root.get("schema");
      return schema != null
          && schema.isTextual()
          && !ApprovalSummaryCodec.SCHEMA.equals(schema.textValue());
    } catch (Exception unparsable) {
      return false;
    }
  }
}
