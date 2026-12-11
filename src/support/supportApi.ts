import { apiClient } from '../apiClient';

export const ticketStates = { OPEN: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决' } as const;
export type TicketState = keyof typeof ticketStates;
export type TicketSummary = {
  id: string;
  title: string;
  status: TicketState;
  version: string;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
};
export type TicketDetail = {
  ticket: TicketSummary;
  description: string;
  links: { kind: 'PLAYER' | 'ORDER' | 'COMMAND'; available: boolean; record: Record<string, unknown> }[];
};
export type TicketEntry = {
  id: string;
  actor: string;
  body: string;
  fromStatus: TicketState | null;
  toStatus: TicketState | null;
  createdAt: string;
};
export type TicketDraft = {
  playerId: string;
  title: string;
  description: string;
  orderTransactionId?: string;
  commandTaskId?: string;
};
export type TicketPage<T> = { items: T[]; nextAfter: string | null };
export type TicketChange = { expectedVersion: string; body: string; status?: TicketState };
export type TicketWorkflow = {
  id: string;
  requestedBy: string;
  reason: string;
  createdAt: string;
  available: boolean;
  workflow: { id: string; key: string; version: number; status: string } | null;
};
export type ReviewOption = { key: string; version: number };
export type TicketReview = {
  expectedVersion: string;
  definitionKey: string;
  definitionVersion: string;
  reason: string;
};

async function read<T>(path: string, signal?: AbortSignal) {
  return (await apiClient<{ data: T }>(path, { signal })).data;
}
async function post<T>(path: string, body: unknown, key: string) {
  return (
    await apiClient<{ data: T }>(path, {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      body: JSON.stringify(body),
    })
  ).data;
}
const base = '/api/support-tickets';
export const listTickets = (state: string, after: string, signal?: AbortSignal) =>
  read<TicketPage<TicketSummary>>(`${base}?status=${encodeURIComponent(state)}&after=${after}`, signal);
export const readTicket = (id: string, signal?: AbortSignal) =>
  read<TicketDetail>(`${base}/${encodeURIComponent(id)}`, signal);
export const readEntries = (id: string, after: string, signal?: AbortSignal) =>
  read<TicketPage<TicketEntry>>(`${base}/${encodeURIComponent(id)}/entries?after=${after}`, signal);
export const createTicket = (body: TicketDraft, key: string) => post<TicketDetail>(base, body, key);
export const changeTicket = (id: string, body: TicketChange, key: string) =>
  post<{ ticket: TicketSummary; entry: TicketEntry }>(
    `${base}/${encodeURIComponent(id)}/${body.status ? 'status' : 'entries'}`,
    body,
    key,
  );
export const validTicketId = (id: string) => /^[1-9][0-9]{0,18}$/.test(id) && BigInt(id) <= 9223372036854775807n;
export const ticketRequestKey = () => `support-${crypto.randomUUID()}`;
export const readTicketWorkflows = (id: string, after: string, signal?: AbortSignal) =>
  read<TicketPage<TicketWorkflow>>(`${base}/${encodeURIComponent(id)}/workflows?after=${after}`, signal);
export const readReviewOptions = (id: string, signal?: AbortSignal) =>
  read<ReviewOption[]>(`${base}/${encodeURIComponent(id)}/workflow-options`, signal);
export const startTicketReview = (id: string, body: TicketReview, key: string) =>
  post<{ ticket: TicketSummary; link: TicketWorkflow }>(`${base}/${encodeURIComponent(id)}/workflows`, body, key);
