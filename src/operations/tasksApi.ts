import { apiClient } from '../apiClient';

export type OperationTask = {
  id: number | string;
  operationKind: string;
  status: string;
  idempotencyKey?: string;
  operatorName?: string;
  targetCount?: number;
  operationId?: string;
  resultMessage?: string;
  requestPayload?: string;
  createdAt?: string;
  updatedAt?: string;
};

const unwrap = <T>(response: { data?: T } | T): T =>
  (response && typeof response === 'object' && 'data' in response ? response.data : response) as T;

export async function listTasks(status = ''): Promise<OperationTask[]> {
  const query = status ? `?status=${encodeURIComponent(status)}` : '?status=';
  return unwrap(await apiClient<{ data: OperationTask[] }>(`/api/operations/tasks${query}`)) || [];
}

export async function getTask(id: string | number): Promise<OperationTask> {
  return unwrap(await apiClient<{ data: OperationTask }>(`/api/operations/tasks/${encodeURIComponent(id)}`));
}

export async function retryTask(id: string | number): Promise<OperationTask> {
  return unwrap(
    await apiClient<{ data: OperationTask }>(`/api/operations/tasks/${encodeURIComponent(id)}/retry`, {
      method: 'POST',
    }),
  );
}
