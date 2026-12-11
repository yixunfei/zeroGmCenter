import { describe, expect, it, vi, beforeEach } from 'vitest';
import { apiClient } from '../apiClient';
import {
  exportRedeemCodes,
  getRedeemCodeStats,
  saveMailDraft,
  updateAnnouncementStatus,
  listMailRecords,
  cancelScheduledMail,
  listScheduledAnnouncements,
  cancelScheduledAnnouncement,
  reconcileScheduledAnnouncement,
  withdrawScheduledAnnouncement,
} from './operationsApi';
import { announcementRequest, mailRequest } from './operationDefinitions';

vi.mock('../apiClient', () => ({ apiClient: vi.fn() }));
const mocked = vi.mocked(apiClient);

describe('operation API helpers', () => {
  beforeEach(() => mocked.mockReset());
  it('saves mail drafts', async () => {
    mocked.mockResolvedValue({ data: { id: 1, status: 'DRAFT' } });
    await saveMailDraft({ title: 'hello' });
    expect(mocked).toHaveBeenCalledWith('/api/operations/mails/drafts', {
      method: 'POST',
      body: JSON.stringify({ title: 'hello' }),
    });
  });
  it('keeps exact mail recipient identifiers and sends only the active target fields', () => {
    const values = { title: 'Mail', region: 'old-region', playerIds: '0009007199254740995\r\nplayer-2\n' };
    expect(mailRequest({ ...values, targetScope: 'PLAYER' }, 'UTC')).toEqual({
      title: 'Mail',
      targetScope: 'PLAYER',
      playerIds: ['0009007199254740995', 'player-2'],
    });
    expect(mailRequest({ ...values, targetScope: 'REGION' }, 'UTC')).toEqual({
      title: 'Mail',
      targetScope: 'REGION',
      region: 'old-region',
    });
    expect(
      mailRequest({ ...values, targetScope: 'ALL', scheduledLocalAt: '2027-01-01T13:00' }, 'Asia/Shanghai'),
    ).toEqual({ title: 'Mail', targetScope: 'ALL', scheduledLocalAt: '2027-01-01T13:00', timezone: 'Asia/Shanghai' });
  });
  it('lists mail lifecycle state and cancels scheduled mail', async () => {
    mocked.mockResolvedValueOnce({
      data: [{ id: 7, status: 'SCHEDULED', scheduledAt: '2026-09-12T10:00:00Z', timezone: 'UTC', retryCount: 1 }],
    });
    expect(await listMailRecords()).toEqual([
      { id: 7, status: 'SCHEDULED', scheduledAt: '2026-09-12T10:00:00Z', timezone: 'UTC', retryCount: 1 },
    ]);
    expect(mocked).toHaveBeenCalledWith('/api/operations/mails');
    mocked.mockResolvedValueOnce({ data: { id: 7, status: 'CANCELLED' } });
    await cancelScheduledMail(7);
    expect(mocked).toHaveBeenCalledWith('/api/operations/mails/7/cancel', { method: 'POST' });
  });
  it('publishes and unpublishes announcements', async () => {
    mocked.mockResolvedValue({ data: { status: 'PUBLISHED' } });
    await updateAnnouncementStatus(9, 'PUBLISHED');
    expect(mocked).toHaveBeenCalledWith('/api/operations/announcements/9/publish', { method: 'POST' });
    await updateAnnouncementStatus(9, 'OFFLINE');
    expect(mocked).toHaveBeenCalledWith('/api/operations/announcements/9/unpublish', { method: 'POST' });
  });
  it('transmits scheduled times as UTC and keeps the immediate announcement payload', () => {
    expect(announcementRequest({ title: 'Notice', publishAt: '', expireAt: '' })).toEqual({ title: 'Notice' });
    expect(
      announcementRequest({ title: 'Notice', publishAt: '2026-11-23T15:30', expireAt: '2026-11-23T16:30:10' }),
    ).toEqual({ title: 'Notice', schedule: { publishAt: '2026-11-23T15:30:00Z', expireAt: '2026-11-23T16:30:10Z' } });
  });
  it('lists scheduled announcements and cancels them by delivery operation ID', async () => {
    const row = {
      deliveryOperationId: 'e4e83420-3559-4b45-9e79-de4a2d22ddcd',
      status: 'SCHEDULED',
      scheduledPublishAt: '2026-11-23T15:30:00Z',
    };
    const signal = new AbortController().signal;
    mocked.mockResolvedValueOnce({ data: [{ id: 7, status: 'DRAFT' }, row] });
    expect(await listScheduledAnnouncements(signal)).toEqual([row]);
    expect(mocked).toHaveBeenCalledWith('/api/operations/announcements', { signal });
    mocked.mockResolvedValueOnce({ data: { ...row, status: 'CANCELLED' } });
    expect((await cancelScheduledAnnouncement(row.deliveryOperationId)).data.status).toBe('CANCELLED');
    expect(mocked).toHaveBeenCalledWith(`/api/operations/announcements/${row.deliveryOperationId}/cancel`, {
      method: 'POST',
    });
  });
  it('checks the remote receipt through the schedule reconciliation endpoint', async () => {
    const operationId = 'e4e83420-3559-4b45-9e79-de4a2d22ddcd';
    mocked.mockResolvedValueOnce({ data: { deliveryOperationId: operationId, status: 'PUBLISHED' } });
    expect((await reconcileScheduledAnnouncement(operationId)).data.status).toBe('PUBLISHED');
    expect(mocked).toHaveBeenCalledWith(`/api/operations/announcements/${operationId}/reconcile`, { method: 'POST' });
  });
  it('sends an announcement withdrawal by its publication operation ID', async () => {
    const operationId = 'e4e83420-3559-4b45-9e79-de4a2d22ddcd';
    mocked.mockResolvedValueOnce({ data: { deliveryOperationId: operationId, status: 'WITHDRAWN' } });
    expect((await withdrawScheduledAnnouncement(operationId)).data.status).toBe('WITHDRAWN');
    expect(mocked).toHaveBeenCalledWith(`/api/operations/announcements/${operationId}/withdraw`, { method: 'POST' });
  });
  it('loads redeem statistics and exports a selected batch', async () => {
    mocked.mockResolvedValue({ data: { generated: 10, redeemed: 3 } });
    await getRedeemCodeStats();
    expect(mocked).toHaveBeenCalledWith('/api/operations/redeem-codes/stats');
    await exportRedeemCodes('summer batch');
    expect(mocked).toHaveBeenCalledWith('/api/operations/redeem-codes/export?batch=summer%20batch');
  });
});
