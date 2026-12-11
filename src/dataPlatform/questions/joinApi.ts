import { apiClient } from '../../apiClient';

export type JoinType = 'INNER' | 'LEFT';
export type JoinInput = { questionId: number; questionVersion: number; keyFields: string[] };
export type JoinRequest = { joinType: JoinType; left: JoinInput; right: JoinInput; outputLimit: number };
export type JoinResult = {
  joinId: string;
  state: 'COMPLETED';
  joinType: JoinType;
  columns: string[];
  rows: Record<string, unknown>[];
  completeness: 'COMPLETE';
  exportable: false;
};

export async function runJoin(id: string, body: JoinRequest, signal: AbortSignal): Promise<JoinResult> {
  const response = await apiClient<{ data: JoinResult }>(`/api/data-platform/joins/${id}`, {
    method: 'POST',
    body: JSON.stringify(body),
    signal,
  });
  return response.data;
}

export async function cancelJoin(id: string): Promise<boolean> {
  const response = await apiClient<{ data: boolean }>(`/api/data-platform/joins/${id}`, { method: 'DELETE' });
  return response.data;
}
