import { describe, expect, it, vi, beforeEach } from 'vitest';
import { getAnalytics, listAdmin, deleteAdmin, listOperations, getAuditLogs } from './adminApi';
import { apiClient } from './apiClient';
vi.mock('./apiClient', () => ({ apiClient: vi.fn() }));
const mocked = vi.mocked(apiClient);
describe('admin API helpers', () => {
  beforeEach(() => mocked.mockReset());
  it('unwraps admin list response items', async () => {
    mocked.mockResolvedValue({ data: { items: [{ id: 1, name: 'demo' }] } });
    expect(await listAdmin('integrations')).toEqual([{ id: 1, name: 'demo' }]);
    expect(mocked).toHaveBeenCalledWith('/api/admin/config/remote-connections');
  });
  it('passes analytics date filters', async () => {
    mocked.mockResolvedValue({ data: { total: 3 } });
    await getAnalytics('overview', { from: '2026-01-01', to: '2026-01-07' });
    expect(mocked).toHaveBeenCalledWith('/api/analytics/overview?from=2026-01-01&to=2026-01-07');
  });
  it('passes analytics date, granularity and segmentation filters', async () => {
    mocked.mockResolvedValue({ data: { total: 3 } });
    await getAnalytics('revenue', {
      from: '2026-01-01',
      to: '2026-01-07',
      granularity: 'week',
      channel: 'web',
      region: 'US',
    });
    expect(mocked).toHaveBeenCalledWith(
      '/api/analytics/revenue?from=2026-01-01&to=2026-01-07&granularity=week&channel=web&region=US',
    );
  });

  it('deletes admin configuration resources', async () => {
    mocked.mockResolvedValue({ data: { deleted: true } });
    await deleteAdmin('api-definitions', 7);
    expect(mocked).toHaveBeenCalledWith('/api/admin/config/api-definitions/7', { method: 'DELETE' });
  });
  it('unwraps operation list responses', async () => {
    mocked.mockResolvedValue({ data: [{ id: 1, title: 'hello' }] });
    expect(await listOperations('mails')).toEqual([{ id: 1, title: 'hello' }]);
    expect(mocked).toHaveBeenCalledWith('/api/operations/mails');
  });
  it('unwraps audit log responses', async () => {
    mocked.mockResolvedValue({ data: [{ operator: 'admin' }] });
    expect(await getAuditLogs()).toEqual([{ operator: 'admin' }]);
    expect(mocked).toHaveBeenCalledWith('/api/audit-logs');
  });
});
