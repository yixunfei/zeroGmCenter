import type { ReactNode } from 'react';
import { hasAllowedRole, hasAllPermissions, hasAnyPermission, hasPermission, useAuth, type Role } from '../auth';

export function Permission({
  permission,
  permissions,
  roles,
  children,
  fallback = null,
  requireAll = false,
}: {
  permission?: string;
  permissions?: string[];
  roles?: Role[];
  children: ReactNode;
  fallback?: ReactNode;
  requireAll?: boolean;
}) {
  const { user, loading } = useAuth();
  if (loading || !user) return <>{fallback}</>;
  const permissionAllowed = permission
    ? hasPermission(user, permission)
    : permissions
      ? requireAll
        ? hasAllPermissions(user, permissions)
        : hasAnyPermission(user, permissions)
      : true;
  const roleAllowed = roles?.length ? hasAllowedRole(user, roles) : true;
  return permissionAllowed && roleAllowed ? <>{children}</> : <>{fallback}</>;
}
