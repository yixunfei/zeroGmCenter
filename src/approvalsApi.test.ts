import { beforeEach, describe, expect, it, vi } from 'vitest';
import { apiClient } from './apiClient';
import { approveApproval, getApproval, listApprovals, rejectApproval } from './operations/approvalsApi';

vi.mock('./apiClient', () => ({ apiClient: vi.fn() }));
const client = vi.mocked(apiClient);

describe('approvals API helpers', () => {
  beforeEach(() => vi.clearAllMocks());
  it('lists approvals with encoded status and unwraps data', async () => {
    client.mockResolvedValue({ data: [{ id: 1, status: 'PENDING' }] });
    await expect(listApprovals('PENDING REVIEW')).resolves.toEqual([{ id: 1, status: 'PENDING' }]);
    expect(client).toHaveBeenCalledWith('/api/operations/approvals?status=PENDING%20REVIEW');
  });
  it('gets detail and posts approve/reject actions', async () => {
    client.mockResolvedValue({ data: { id: 'a1', status: 'APPROVED' } });
    await getApproval('a1');
    expect(client).toHaveBeenCalledWith('/api/operations/approvals/a1');
    await approveApproval('a1', '通过');
    expect(client).toHaveBeenCalledWith(
      '/api/operations/approvals/a1/approve',
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ comment: '通过' }) }),
    );
    await rejectApproval('a1', '信息不足');
    expect(client).toHaveBeenCalledWith(
      '/api/operations/approvals/a1/reject',
      expect.objectContaining({ method: 'POST', body: JSON.stringify({ comment: '信息不足' }) }),
    );
  });
});
