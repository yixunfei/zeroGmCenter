import { apiClient } from './apiClient';

export type PageAttachment = {
  id: string;
  filename: string;
  bytes: number;
  sha256: string;
  expiresAt: string;
};

export type CommandAttachment = Pick<PageAttachment, 'filename' | 'bytes'> & {
  field: string;
  downloadAvailable: boolean;
};

export async function uploadPageAttachment(file: File, signal: AbortSignal) {
  const body = new FormData();
  body.set('file', file);
  return (await apiClient<{ data: PageAttachment }>('/api/page-attachments', { method: 'POST', body, signal })).data;
}

export async function listCommandAttachments(id: number | string, signal?: AbortSignal) {
  return (await apiClient<{ data: CommandAttachment[] }>(`/api/commands/${id}/attachments`, { signal })).data;
}

export function getCommandAttachment(id: number | string, field: string, signal: AbortSignal) {
  return apiClient<Blob>(`/api/commands/${id}/attachments/${encodeURIComponent(field)}/content`, {
    headers: { Accept: 'text/plain' },
    responseType: 'blob',
    signal,
  });
}
