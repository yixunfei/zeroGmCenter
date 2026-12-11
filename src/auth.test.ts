import { describe, expect, it } from 'vitest';
import { hasAllPermissions, hasAnyPermission, hasAllowedRole, hasPermission, type AuthUser } from './auth';

describe('authorization helpers', () => {
  const user: AuthUser = {
    username: 'operator',
    role: 'OPERATOR',
    roles: ['APPROVER'],
    permissions: ['players:read', 'config:*'],
  };
  it('matches roles and permissions case-insensitively', () => {
    expect(hasAllowedRole(user, ['approver'])).toBe(true);
    expect(hasPermission(user, 'PLAYERS:READ')).toBe(true);
    expect(hasPermission(user, 'config:write')).toBe(true);
  });
  it('supports any/all checks and safely rejects missing permissions', () => {
    expect(hasAnyPermission(user, ['admin:read', 'players:read'])).toBe(true);
    expect(hasAllPermissions(user, ['players:read', 'config:write'])).toBe(true);
    expect(hasPermission({ ...user, permissions: undefined }, 'players:read')).toBe(false);
  });
});
