import { apiClient } from '../apiClient';
import type { Aggregation, FilterGroup, RelativeTime } from '../dataPlatform/types';

export type PendingExportApproval = {
  id: number;
  owner: string;
  gameId: number;
  questionName: string | null;
  format: string | null;
  pendingExpiresAt: string | null;
  pendingExpired: boolean;
};

export type PendingExportApprovalPage = {
  items: PendingExportApproval[];
  hasMore: boolean;
  nextAfterId: number | null;
};

export type FrozenFilter = {
  field: string;
  operator: string;
  valueRedacted: boolean;
  value?: unknown;
  candidates?: unknown[];
  relativeTime?: RelativeTime;
  bounds?: { startInclusive: string; endExclusive: string };
};

export type ExportApprovalDetail = {
  id: number;
  name: string;
  owner: string;
  gameId: number | null;
  approval: {
    state: string;
    fingerprint: string | null;
    decidable: boolean;
    format: string | null;
    allowedMaxRows: number | null;
    allowedMaxBytes: number | null;
    pendingExpiresAt: string | null;
    pendingExpired: boolean;
    factsComplete: boolean;
    valuesVisible: boolean;
    query: {
      fields: string[];
      filters: FrozenFilter[];
      filterGroup?: FilterGroup<FrozenFilter> | null;
      aggregation?: Pick<Aggregation, 'groups' | 'timeBuckets'> | null;
    } | null;
  } | null;
};

export const isExportApprovalId = (id: number | null): id is number => id != null && Number.isSafeInteger(id) && id > 0;

export async function listPendingExportApprovals(
  afterId: number | null,
  signal: AbortSignal,
): Promise<PendingExportApprovalPage> {
  const query = new URLSearchParams({ limit: '25' });
  if (afterId !== null) query.set('afterId', String(afterId));
  const response = await apiClient<{ data: PendingExportApprovalPage }>(
    `/api/data-platform/approvals/pending?${query}`,
    { signal },
  );
  return response.data;
}

export async function getExportApprovalDetail(id: number, signal: AbortSignal): Promise<ExportApprovalDetail> {
  const response = await apiClient<{ data: ExportApprovalDetail }>(`/api/data-platform/jobs/${id}`, { signal });
  return response.data;
}

export type ExportApprovalVerdict = 'approve' | 'reject';

export async function decideExportApproval(id: number, verdict: ExportApprovalVerdict, approvalFingerprint: string) {
  const response = await apiClient<{ data: { jobId: number; approvalState: string } }>(
    `/api/data-platform/jobs/${id}/${verdict}`,
    { method: 'POST', body: JSON.stringify({ approvalFingerprint }) },
  );
  const expected = verdict === 'approve' ? 'APPROVED' : 'REJECTED';
  if (response.data?.jobId !== id || response.data.approvalState !== expected) {
    throw new Error('Unexpected approval decision result');
  }
}
