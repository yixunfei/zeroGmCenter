import { apiClient } from '../../apiClient';
import type { ReadResult } from '../types';
import type { Dashboard, DashboardCatalog, DashboardForm, QuestionReferences, RefreshResult } from './types';

async function request<T>(path: string, method = 'GET', body?: unknown, signal?: AbortSignal): Promise<T> {
  const response = await apiClient<{ data: T }>(`/api/data-platform${path}`, {
    method,
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    ...(signal === undefined ? {} : { signal }),
  });
  return response.data;
}
export const dashboardCatalog = (game: number, search = '', page = 0) =>
  request<DashboardCatalog>(`/dashboards?${new URLSearchParams({ gameId: String(game), search, page: String(page) })}`);
export const getDashboard = (id: number) => request<Dashboard>(`/dashboards/${id}`);
export const saveDashboard = (body: DashboardForm, id?: number) =>
  request<Dashboard>(`/dashboards${id ? `/${id}` : ''}`, id ? 'PUT' : 'POST', body);
export const deleteDashboard = (id: number, version: number) =>
  request<void>(`/dashboards/${id}?version=${version}`, 'DELETE');
/**
 * One request runs every card server-side under a bounded concurrency pool with hard time limits.
 * Pass a signal so the caller can cancel the request when the board unmounts or the game switches.
 */
export const refreshDashboard = (id: number, signal?: AbortSignal) =>
  request<RefreshResult>(`/dashboards/${id}/refresh`, 'POST', undefined, signal);
export const drilldownDashboardCard = (
  id: number,
  cardId: number,
  version: number,
  group: Record<string, unknown>,
  signal: AbortSignal,
  drilldownToken?: string,
) =>
  request<ReadResult>(
    `/dashboards/${id}/cards/${cardId}/drilldown`,
    'POST',
    { version, group, drilldownToken },
    signal,
  );
/** One-click upgrade of a drifted card: server revalidates params and view, then re-pins the version. */
export const revalidateDashboardCard = (id: number, cardId: number) =>
  request<Dashboard>(`/dashboards/${id}/cards/${cardId}/revalidate`, 'POST');
/** Reference counts of a saved question; the same numbers the server's delete guard enforces. */
export const questionReferences = (id: number) => request<QuestionReferences>(`/questions/${id}/references`);
