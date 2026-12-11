package com.gmweb.queryexecution.approval.query;

/**
 * 摘要投影的四态展示状态（R3 §2.4.2、§3.3）。
 *
 * <p>四种状态都只影响展示：不阻塞详情、不阻塞 pending 列表、不参与裁决/CAS/预算/claim。
 */
public enum SummaryStatus {
  /** 列值为严格 schema v1 且经 {@code ApprovalSummaryCodec.decode} 成功。 */
  AVAILABLE,
  /** 列值为 NULL（V52 之前的行）。 */
  UNAVAILABLE,
  /** 列值无法通过严格解码（非法 JSON/结构或缺字段/未知枚举）。 */
  CORRUPT,
  /** 合法 JSON 对象，但 schema 不是受支持的版本。 */
  UNSUPPORTED
}
