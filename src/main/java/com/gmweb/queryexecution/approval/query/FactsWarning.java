package com.gmweb.queryexecution.approval.query;

/**
 * 五列完整性提示（R3 §1.1.2）：固定顺序、展示用。
 *
 * <p>不是查询门禁、不是裁决门禁、不是领取门禁：缺列行照常返回、照常可裁决（§3.5）。
 * 指纹缺失没有对应提示项（200 路径 fp 已匹配非空），只体现在 {@code factsComplete=false}。
 */
public enum FactsWarning {
  /** approval_rules_version 为 NULL。 */
  RULES_VERSION_MISSING,
  /** allowed_max_rows 或 allowed_max_bytes 任一为 NULL。 */
  BUDGET_MISSING,
  /** format 为 NULL（或不是受控格式值，无法展示）。 */
  FORMAT_MISSING
}
