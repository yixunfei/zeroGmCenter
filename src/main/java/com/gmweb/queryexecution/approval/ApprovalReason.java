package com.gmweb.queryexecution.approval;

/**
 * 受控判定原因类别（R5 §2.1–2.2）。只含类别码，不包含过滤值、字段值、
 * 凭据或连接串。输出若只记录一个主要原因，按声明顺序取最先命中者，
 * 保持 REJECT 优先于 REQUIRED 的稳定优先级。
 */
public enum ApprovalReason {
  // ---- REJECT 类别（请求本身不可受理，与规模无关）----
  /** 主体缺 export:request 许可。 */
  PERMISSION_DENIED,
  /** 字段 EXPORT 拒绝。 */
  FIELD_EXPORT_DENIED,
  /** HTTP 源无完整分页协议，不能完整导出（非 HTTP 源不产生本类别）。 */
  INCOMPLETE_HTTP_PAGINATION,
  /** 格式不受支持或 writer 未落地（如当前 JSON）。 */
  FORMAT_NOT_EXECUTABLE,
  /** 原始显式正请求超过可批准硬天花板（不截小后接受）。 */
  REQUEST_EXCEEDS_HARD_CEILING,
  /** 归一化后 rows&lt;1 或 bytes&lt;1024，预算不可执行。 */
  BUDGET_BELOW_MINIMUM,

  // ---- REQUIRED 类别 ----
  /** 敏感类别或允许但脱敏字段命中。 */
  SENSITIVE_FIELDS,
  /** 行/字节估计达到或超过已配置阈值（恰等必审）。 */
  SIZE_AT_OR_ABOVE_THRESHOLD,
  /** 行或字节估计 UNKNOWN（保守）。 */
  SIZE_UNKNOWN,
  /** 范围超出免审域、计划代发等需审批类别，或类别未配置/无法可靠分类（保守）。 */
  SCOPE_REQUIRES_APPROVAL,
  /** 阈值未配置的保守兜底：一切非 REJECT 请求 REQUIRED（P-1 未定）。 */
  THRESHOLD_UNCONFIGURED,

  // ---- NOT_REQUIRED 占位 ----
  /** 未命中任何 REJECT/REQUIRED 条件；免审占位原因，不虚构命中。 */
  NONE_REQUIRED
}
