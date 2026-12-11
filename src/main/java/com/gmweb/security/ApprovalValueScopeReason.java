package com.gmweb.security;

/**
 * 非 owner 审批人“无值披露覆盖”的受控原因（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1，R3 §4.2、§4.4）。
 *
 * <p>只表达 actor 自己的授权解析状态：不回显 scope id/key、permission id、role 名或其他租户事实；
 * 覆盖成立时不产生原因（详情 DTO 的 {@code valueScopeReason} 为 null）。
 */
public enum ApprovalValueScopeReason {
  /** 无启用 member，或 member 没有任何启用 assignment；旧 users.role 回退不构成值范围。 */
  NO_ASSIGNMENT,
  /** 存在承载目标 permission 的启用 assignment，其范围与任务不匹配。 */
  UNMAPPED_SCOPE,
  /** 有启用 assignment，但没有同时满足 role/scope/permission/租户条件的可用覆盖。 */
  NO_COVERING_SCOPE
}
