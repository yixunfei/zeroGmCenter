import { apiClient } from '../../apiClient';
import type { PreviewRequest, ReadResult, QueryPage } from '../types';
import type {
  ManagedQuestion,
  PlanReview,
  PreviewPlan,
  Question,
  QuestionCatalog,
  QuestionDirectory,
  QuestionForm,
  QuestionVisualization,
  TeamOption,
  Visibility,
} from './types';

async function request<T>(
  path: string,
  method = 'GET',
  body?: unknown,
  signal?: AbortSignal,
  key?: string,
): Promise<T> {
  const response = await apiClient<{ data: T }>(`/api/data-platform${path}`, {
    method,
    signal,
    ...(key ? { headers: { 'Idempotency-Key': key } } : {}),
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  return response.data;
}
export const previewPlan = (dataset: number, body: PreviewRequest) =>
  request<PreviewPlan>(`/read/${dataset}/plan`, 'POST', body);
export type CatalogPosition = Pick<Question, 'id' | 'updatedAt'>;
function directoryParams(game: number, search: string, page: number, favoriteOnly: boolean, before?: CatalogPosition) {
  const params = new URLSearchParams({
    gameId: String(game),
    search,
    page: String(page),
    favoriteOnly: String(favoriteOnly),
  });
  if (before) {
    params.set('beforeTime', before.updatedAt);
    params.set('beforeId', String(before.id));
  }
  return params;
}
export function questionCatalog(game: number, search = '', page = 0, favoriteOnly = false, before?: CatalogPosition) {
  return request<QuestionCatalog>(`/questions?${directoryParams(game, search, page, favoriteOnly, before)}`);
}
export function questionDirectory(
  game: number,
  search: string,
  page: number,
  favoriteOnly: boolean,
  visibility: Visibility | '',
  before?: CatalogPosition,
) {
  const params = directoryParams(game, search, page, favoriteOnly, before);
  if (visibility) params.set('visibility', visibility);
  return request<QuestionDirectory>(`/questions/directory?${params}`);
}
export const getQuestion = (id: number) => request<Question>(`/questions/${id}`);
export const getManagedQuestion = (id: number) => request<ManagedQuestion>(`/questions/${id}/management`);
export const saveQuestion = (body: QuestionForm, id?: number, key?: string) =>
  request<Question>(`/questions${id ? `/${id}` : ''}`, id ? 'PUT' : 'POST', body, undefined, key);
export const copyQuestion = (id: number, body: { version: number; name: string }, key: string) =>
  request<Question>(`/questions/${id}/copy`, 'POST', body, undefined, key);
export const changeQuestionSharing = (
  id: number,
  body: { version: number; visibility: Visibility; teamId: number | null },
) => request<ManagedQuestion>(`/questions/${id}/sharing`, 'PUT', body);
export const deleteQuestion = (question: Pick<Question, 'id' | 'version'>) =>
  request<void>(`/questions/${question.id}?version=${question.version}`, 'DELETE');
export const favoriteQuestion = (id: number, favorite: boolean) =>
  request<void>(`/questions/${id}/favorite`, 'PUT', { favorite });
export const saveQuestionVisualization = (id: number, body: QuestionVisualization) =>
  request<Question>(`/questions/${id}/visualization`, 'PUT', body);
export const shareQuestionVisualization = (id: number, body: QuestionVisualization) =>
  request<Question>(`/questions/${id}/visualization/shared`, 'PUT', body);
export const runQuestion = (question: Pick<Question, 'id' | 'version'>, signal?: AbortSignal) =>
  request<ReadResult>(`/questions/${question.id}/run`, 'POST', { version: question.version }, signal);
export const runQuestionWithParameters = (
  question: Pick<Question, 'id' | 'version'>,
  parameters: Record<string, unknown>,
  signal?: AbortSignal,
) => request<ReadResult>(`/questions/${question.id}/run`, 'POST', { version: question.version, parameters }, signal);
export const drilldownQuestion = (
  question: Pick<Question, 'id' | 'version'>,
  group: Record<string, unknown>,
  parameters: Record<string, unknown> | undefined,
  signal: AbortSignal,
  drilldownToken?: string,
) =>
  request<ReadResult>(
    `/questions/${question.id}/drilldown`,
    'POST',
    { version: question.version, group, parameters, drilldownToken },
    signal,
  );
export const questionPlan = (id: number) => request<PlanReview>(`/questions/${id}/plan`);
export const questionTeams = (game: number) => request<TeamOption[]>(`/questions/teams?gameId=${game}`);
export const openDatasetSession = (dataset: number, body: PreviewRequest) =>
  request<QueryPage>(`/read/${dataset}/sessions`, 'POST', body);
export const openQuestionSession = (question: Pick<Question, 'id' | 'version'>, parameters?: Record<string, unknown>) =>
  request<QueryPage>(`/questions/${question.id}/sessions`, 'POST', { version: question.version, parameters });
export const nextQueryPage = (page: QueryPage) =>
  request<QueryPage>(`/sessions/${page.cursor}/next`, 'POST', { sequence: page.sequence + 1 });
export const closeQuerySession = (cursor: string) => request<void>(`/sessions/${cursor}`, 'DELETE');
