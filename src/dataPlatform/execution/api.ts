import { apiClient } from '../../apiClient';
export type ExportFormat = 'CSV' | 'JSON';
export type Job = {
  id: number;
  questionId: number;
  name: string;
  scheduleId: number | null;
  status: string;
  approvalState?: 'PENDING' | 'NOT_REQUIRED' | 'APPROVED' | 'REJECTED' | 'EXPIRED' | null;
  format?: ExportFormat | null;
  attempts: number;
  rowCount: number;
  byteCount: number;
  failure: string | null;
  consistency: string | null;
  createdAt: string;
  finishedAt: string | null;
  expiresAt: string | null;
};
export type ScheduleForm = {
  name: string;
  questionId: number;
  questionVersion: number;
  intervalMinutes: number;
  enabled: boolean;
  firstRunAt: string;
  version: number;
};
export type Schedule = Omit<ScheduleForm, 'firstRunAt'> & {
  id: number;
  gameId: number;
  nextRunAt: string;
  lastRunAt: string | null;
  failure: string | null;
};
export type Limits = { rows: number; bytes: number; dailyRows: number; retentionSeconds: number };
async function request<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const value = await apiClient<{ data: T }>(`/api/data-platform${path}`, {
    method,
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  return value.data;
}
export const exportQuery = (
  id: number,
  version: number,
  requestKey: string,
  format: ExportFormat = 'CSV',
  options?: { requestedMaxRows?: number; parameters?: Record<string, unknown> },
) => request<Job>(`/questions/${id}/exports`, 'POST', { version, requestKey, format, ...options });
export const listJobs = (game: number, page: number) =>
  request<{ items: Job[]; page: number; hasMore: boolean }>(`/jobs?gameId=${game}&page=${page}`);
export const cancelJob = (id: number) => request<void>(`/jobs/${id}/cancel`, 'POST');
export const exportMediaTypes: Record<ExportFormat, string> = {
  CSV: 'text/csv;charset=utf-8',
  JSON: 'application/json;charset=utf-8',
};
export const exportContent = (id: number, format: ExportFormat) =>
  apiClient<string>(`/api/data-platform/jobs/${id}/content`, {
    responseType: 'text',
    headers: { Accept: exportMediaTypes[format] },
  });
export const listSchedules = (game: number) => request<Schedule[]>(`/schedules?gameId=${game}`);
export const saveSchedule = (form: ScheduleForm, id?: number) =>
  request<Schedule>(`/schedules${id ? `/${id}` : ''}`, id ? 'PUT' : 'POST', form);
export const pauseSchedule = (schedule: Schedule) =>
  request<void>(`/schedules/${schedule.id}/pause`, 'POST', { version: schedule.version });
export const triggerSchedule = (schedule: Schedule, requestKey: string) =>
  request<Job>(`/schedules/${schedule.id}/trigger`, 'POST', { version: schedule.version, requestKey });
export const deleteSchedule = (schedule: Schedule) =>
  request<void>(`/schedules/${schedule.id}?version=${schedule.version}`, 'DELETE');
export const executionLimits = () => request<Limits>('/execution-limits');
