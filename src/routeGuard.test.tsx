import { render, screen, cleanup } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { AuthProvider, ProtectedRoute, canAccess } from './auth';
import { MemoryRouter } from 'react-router-dom';
import { ROUTE_ACCESS, routeAccess } from './navigation';

afterEach(() => cleanup());

describe('route authorization', () => {
  it('combines role and permission requirements', () => {
    const user = { username: 'operator', role: 'OPERATOR', permissions: ['config:read'] };
    expect(canAccess(user, ['OPERATOR'], ['config:read'])).toBe(true);
    expect(canAccess(user, ['ADMIN'], ['config:read'])).toBe(false);
    expect(canAccess(user, ['OPERATOR'], ['config:write'])).toBe(false);
  });
  it('opens workflows for a granted reader and keeps ungranted legacy roles out', () => {
    const rule = routeAccess('/workflows');
    expect(
      canAccess(
        { username: 'assigned', role: 'VIEWER', permissions: ['workflow:read'] },
        rule?.roles,
        rule?.permissions,
      ),
    ).toBe(true);
    expect(canAccess({ username: 'reader', role: 'VIEWER', permissions: [] }, rule?.roles, rule?.permissions)).toBe(
      false,
    );
    expect(canAccess({ username: 'reviewer', role: 'APPROVER', permissions: [] }, rule?.roles, rule?.permissions)).toBe(
      false,
    );
  });
  it('defines metadata for every business route and resolves nested routes', () => {
    const businessRoutes = [
      '/dashboard',
      '/players',
      '/users',
      '/tasks',
      '/scheduled-jobs',
      '/approvals',
      '/mail',
      '/audit',
      '/integrations',
      '/secrets',
      '/data-sources',
      '/sdk-integrations',
      '/api-definitions',
      '/api-parameters',
      '/module-bindings',
      '/pages',
      '/analytics',
      '/games',
      '/resources',
      '/queries',
      '/commands',
      '/exports',
      '/workflows',
      '/connectors',
      '/tenant-settings',
      '/security-governance',
      '/mutations',
    ];
    businessRoutes.forEach((path) => expect(ROUTE_ACCESS[path]).toBeDefined());
    expect(routeAccess('/players/42')).toEqual(ROUTE_ACCESS['/players']);
  });

  it('renders a stable forbidden state for an authenticated user without a required role', () => {
    render(
      <MemoryRouter>
        <AuthProvider>
          <ProtectedRoute roles={['ADMIN']}>
            <span>受保护页面</span>
          </ProtectedRoute>
        </AuthProvider>
      </MemoryRouter>,
    );
    expect(screen.queryByText('受保护页面')).toBeNull();
  });
});
