package com.gmweb.security;

import java.util.Objects;

/**
 * {@link AuthorizationService#resolveScopedPermission} 的只读结果：覆盖成立时原因为 null。
 *
 * <p>失败闭合：只有真正解析到“启用 member + 启用 assignment + 启用且同租户的覆盖 scope +
 * 该 role 含目标 permission”才是 {@link #covering()}；其余一律带受控原因。
 */
public record ScopedPermissionOutcome(ApprovalValueScope scope, ApprovalValueScopeReason reason) {

  public ScopedPermissionOutcome {
    if ((scope == null) == (reason == null)) {
      throw new IllegalArgumentException("覆盖结果与原因必须互斥");
    }
  }

  public boolean covering() {
    return scope != null;
  }

  public static ScopedPermissionOutcome granted(ApprovalValueScope scope) {
    return new ScopedPermissionOutcome(Objects.requireNonNull(scope, "scope"), null);
  }

  public static ScopedPermissionOutcome denied(ApprovalValueScopeReason reason) {
    return new ScopedPermissionOutcome(null, Objects.requireNonNull(reason, "reason"));
  }
}
