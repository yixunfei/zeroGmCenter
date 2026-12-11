import { apiClient } from '../apiClient';
import type { OperationKind, OperationPreview, OperationResult } from '../types/operations';
import type { GameRewardItem } from '../playerApi';

export function operationPath(kind: OperationKind) {
  return `/api/operations/${kind}`;
}

export function createIdempotencyKey(kind: OperationKind) {
  return `${kind}-${globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random()}`}`;
}

export function previewOperation(kind: OperationKind, body: Record<string, unknown>) {
  return apiClient<{ success: boolean; data: OperationPreview }>(`${operationPath(kind)}/preview`, {
    method: 'POST',
    body: JSON.stringify(body),
  });
}

export function submitOperation(kind: OperationKind, body: Record<string, unknown>, idempotencyKey: string) {
  const path = kind === 'data-mutations' ? operationPath(kind) : operationPath(kind);
  return apiClient<{ success: boolean; data: OperationResult }>(path, {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: JSON.stringify(body),
  });
}

export function listOperations(kind: OperationKind) {
  return apiClient<{ success: boolean; data: unknown[] }>(operationPath(kind));
}

/** Operation-specific helpers keep endpoint construction in one place for the operations UI. */
export function saveMailDraft(body: Record<string, unknown>) {
  return apiClient(`${operationPath('mails')}/drafts`, { method: 'POST', body: JSON.stringify(body) });
}

export async function searchMailRewardItems(query: string, signal: AbortSignal) {
  const params = new URLSearchParams({ q: query });
  const response = await apiClient<{ data: GameRewardItem[] }>(`${operationPath('mails')}/reward-items?${params}`, {
    signal,
  });
  return response.data;
}

/** Lists mail records so scheduled/draft lifecycle state can be shown in the UI. */
export async function listMailRecords(): Promise<MailRecord[]> {
  const response = await apiClient<{ success?: boolean; data?: MailRecord[] } | MailRecord[]>(operationPath('mails'));
  return Array.isArray(response) ? response : response.data || [];
}

/** Cancels a scheduled mail without changing the approval or task lifecycle. */
export function cancelScheduledMail(id: string | number) {
  return apiClient(`${operationPath('mails')}/${encodeURIComponent(id)}/cancel`, { method: 'POST' });
}

export type MailRecord = {
  id: string | number;
  title?: string;
  status?: string;
  scheduledAt?: string;
  timezone?: string;
  retryCount?: number;
  retry?: number;
  targetScope?: string;
  idempotencyKey?: string;
};

export function updateAnnouncementStatus(id: string | number, status: 'PUBLISHED' | 'OFFLINE') {
  return apiClient(`${operationPath('announcements')}/${id}/${status === 'PUBLISHED' ? 'publish' : 'unpublish'}`, {
    method: 'POST',
  });
}

export type ScheduledAnnouncement = {
  deliveryOperationId: string;
  title: string;
  region: string;
  status: string;
  scheduledPublishAt: string;
  scheduledExpireAt?: string;
  deliveryNote?: string;
  receiptLookupAvailable?: boolean;
  withdrawalAvailable?: boolean;
  withdrawalOperationId?: string;
  withdrawalStatus?: string;
};

export async function listScheduledAnnouncements(signal: AbortSignal) {
  const response = await apiClient<{ data: ScheduledAnnouncement[] }>(operationPath('announcements'), { signal });
  return response.data.filter((notice) => Boolean(notice.scheduledPublishAt) && Boolean(notice.deliveryOperationId));
}

export function cancelScheduledAnnouncement(operationId: string) {
  return apiClient<{ data: ScheduledAnnouncement }>(
    `${operationPath('announcements')}/${encodeURIComponent(operationId)}/cancel`,
    { method: 'POST' },
  );
}

export function reconcileScheduledAnnouncement(operationId: string) {
  return apiClient<{ data: ScheduledAnnouncement }>(
    `${operationPath('announcements')}/${encodeURIComponent(operationId)}/reconcile`,
    { method: 'POST' },
  );
}

export function withdrawScheduledAnnouncement(operationId: string) {
  return apiClient<{ data: ScheduledAnnouncement }>(
    `${operationPath('announcements')}/${encodeURIComponent(operationId)}/withdraw`,
    { method: 'POST' },
  );
}

export function getRedeemCodeStats() {
  return apiClient(`${operationPath('redeem-codes')}/stats`);
}

export async function exportRedeemCodes(batch?: string) {
  const query = batch ? `?batch=${encodeURIComponent(batch)}` : '';
  return apiClient<string>(`${operationPath('redeem-codes')}/export${query}`);
}
