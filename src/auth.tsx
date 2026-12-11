import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { Navigate, useLocation } from 'react-router-dom';
import {
  apiClient,
  clearAccessToken,
  getAccessToken,
  logout as logoutSession,
  refreshSession,
  setAccessToken,
} from './apiClient';

export type Role = 'ADMIN' | 'OPERATOR' | 'VIEWER' | string;
export type AuthUser = { username: string; role: Role; roles?: Role[]; permissions?: string[]; tenantId?: number };
type AuthContextValue = {
  user: AuthUser | null;
  loading: boolean;
  login: (token?: string, user?: Partial<AuthUser>) => Promise<void>;
  logout: () => Promise<void>;
};
const AuthContext = createContext<AuthContextValue | null>(null);

export function hasAllowedRole(user: AuthUser, allowedRoles: Role[]): boolean {
  const userRoles = [user.role, ...(user.roles || [])].map((value) => String(value).toUpperCase());
  return allowedRoles.some((allowedRole) => userRoles.includes(String(allowedRole).toUpperCase()));
}

export function hasPermission(user: AuthUser, permission: string): boolean {
  const required = permission.trim().toLowerCase();
  if (!required) return false;
  const roles = [user.role, ...(user.roles || [])].map((value) => String(value).toUpperCase());
  if (roles.includes('ADMIN')) return true;
  return (user.permissions || []).some((value) => {
    const granted = String(value).trim().toLowerCase();
    return granted === required || (granted.endsWith(':*') && required.startsWith(granted.slice(0, -1)));
  });
}

export function hasAnyPermission(user: AuthUser, permissions: string[]): boolean {
  return permissions.some((permission) => hasPermission(user, permission));
}

export function hasAllPermissions(user: AuthUser, permissions: string[]): boolean {
  return permissions.every((permission) => hasPermission(user, permission));
}

export function canAccess(user: AuthUser, roles?: Role[], permissions?: string[]): boolean {
  return (
    (!roles?.length || hasAllowedRole(user, roles)) && (!permissions?.length || hasAllPermissions(user, permissions))
  );
}

function normalizeMe(value: any, fallback?: Partial<AuthUser>): AuthUser {
  const me = value?.data ?? value;
  return {
    username: (typeof me === 'string' ? me : me?.username) || fallback?.username || '',
    role: me?.role || me?.roles?.[0] || fallback?.role || 'VIEWER',
    roles: me?.roles,
    permissions: me?.permissions,
    tenantId: me?.tenantId,
  };
}
export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<AuthUser | null>(null);
  const [loading, setLoading] = useState(true);
  useEffect(() => {
    let active = true;
    (async () => {
      const restored = await refreshSession();
      if (!restored && !getAccessToken()) {
        if (active) setLoading(false);
        return;
      }
      try {
        const me = await apiClient('/api/auth/me');
        if (active) setUser(normalizeMe(me));
      } catch {
        clearAccessToken();
        if (active) setUser(null);
      } finally {
        if (active) setLoading(false);
      }
    })();
    return () => {
      active = false;
    };
  }, []);
  const value = useMemo<AuthContextValue>(
    () => ({
      user,
      loading,
      login: async (token, fallback) => {
        if (token) setAccessToken(token);
        const me = await apiClient('/api/auth/me');
        setUser(normalizeMe(me, fallback));
      },
      logout: async () => {
        try {
          await logoutSession();
        } finally {
          setUser(null);
        }
      },
    }),
    [user, loading],
  );
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}
export function useAuth() {
  const value = useContext(AuthContext);
  if (!value) throw new Error('useAuth must be used within AuthProvider');
  return value;
}
export function ProtectedRoute({
  children,
  roles,
  permissions,
}: {
  children: ReactNode;
  roles?: Role[];
  permissions?: string[];
}) {
  const { user, loading } = useAuth();
  const location = useLocation();
  if (loading)
    return (
      <div className="panel">
        <p className="muted">正在恢复登录状态…</p>
      </div>
    );
  if (!user) return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  if (roles && !hasAllowedRole(user, roles))
    return (
      <div className="panel">
        <p className="error">权限不足</p>
      </div>
    );
  if (permissions && !hasAllPermissions(user, permissions))
    return (
      <div className="panel">
        <p className="error">权限不足</p>
      </div>
    );
  return <>{children}</>;
}
