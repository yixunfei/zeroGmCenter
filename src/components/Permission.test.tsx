import { render, screen, cleanup } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { AuthProvider } from '../auth';
import { Permission } from './Permission';

afterEach(() => cleanup());

describe('Permission', () => {
  it('renders a fallback while no authenticated user is present', () => {
    render(
      <AuthProvider>
        <Permission permission="players:read" fallback={<span>无权限</span>}>
          <span>受保护按钮</span>
        </Permission>
      </AuthProvider>,
    );
    expect(screen.queryByText('受保护按钮')).toBeNull();
    expect(screen.getByText('无权限')).toBeTruthy();
  });
});
