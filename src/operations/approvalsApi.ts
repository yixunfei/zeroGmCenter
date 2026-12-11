import { apiClient } from '../apiClient';

export type ApprovalStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'CANCELLED' | string;
export type ApprovalRequest = {
  id: number | string;
  operationKind?: string;
  status: ApprovalStatus;
  submitterName?: string;
  submitterUsername?: string;
  requesterName?: string;
  operatorName?: string;
  reason?: string;
  requestPayload?: unknown;
  operationId?: string;
  createdAt?: string;
  updatedAt?: string;
  approvedAt?: string;
  rejectedAt?: string;
  approverName?: string;
  reviewerName?: string;
  reviewComment?: string;
  targetCount?: number;
};

const unwrap = <T>(response: { data?: T } | T): T =>
  (response && typeof response === 'object' && 'data' in response ? response.data : response) as T;

export async function listApprovals(status = ''): Promise<ApprovalRequest[]> {
  const query = status ? `?status=${encodeURIComponent(status)}` : '?status=';
  const response = await apiClient<{ data: ApprovalRequest[] }>(`/api/operations/approvals${query}`);
  return unwrap(response) || [];
}

export async function getApproval(id: string | number): Promise<ApprovalRequest> {
  return unwrap(await apiClient<{ data: ApprovalRequest }>(`/api/operations/approvals/${encodeURIComponent(id)}`));
}

export async function approveApproval(id: string | number, comment?: string): Promise<ApprovalRequest> {
  return unwrap(
    await apiClient<{ data: ApprovalRequest }>(`/api/operations/approvals/${encodeURIComponent(id)}/approve`, {
      method: 'POST',
      body: JSON.stringify(comment ? { comment } : {}),
    }),
  );
}

export async function rejectApproval(id: string | number, comment: string): Promise<ApprovalRequest> {
  return unwrap(
    await apiClient<{ data: ApprovalRequest }>(`/api/operations/approvals/${encodeURIComponent(id)}/reject`, {
      method: 'POST',
      body: JSON.stringify({ comment }),
    }),
  );
}
