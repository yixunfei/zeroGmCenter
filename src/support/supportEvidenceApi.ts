import { apiClient } from '../apiClient';
import type { TicketSummary } from './supportApi';

export type SupportEvidence = {
  id: string;
  filename: string;
  bytes: number;
  sha256: string;
  caption: string;
  uploadedBy: string;
  createdAt: string;
};
export type EvidenceLimits = {
  maxFileBytes: number;
  maxFilesPerTicket: number;
  maxTicketBytes: number;
  maxTenantBytes: number;
};
export type EvidenceListing = { items: SupportEvidence[]; nextAfter: string | null; limits: EvidenceLimits };
export type EvidenceForm = { expectedVersion: string; caption: string };
const base = (id: string) => `/api/support-tickets/${encodeURIComponent(id)}/evidence`;

export async function readEvidence(id: string, after: string, signal?: AbortSignal) {
  return (await apiClient<{ data: EvidenceListing }>(`${base(id)}?after=${encodeURIComponent(after)}`, { signal }))
    .data;
}
export async function uploadEvidence(id: string, file: File, form: EvidenceForm, key: string, signal?: AbortSignal) {
  const body = new FormData();
  body.set('file', file);
  body.set('expectedVersion', form.expectedVersion);
  body.set('caption', form.caption);
  return (
    await apiClient<{ data: { ticket: TicketSummary; evidence: SupportEvidence } }>(base(id), {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      body,
      signal,
    })
  ).data;
}
export async function downloadEvidence(id: string, file: SupportEvidence, signal: AbortSignal) {
  const blob = await apiClient<Blob>(`${base(id)}/${encodeURIComponent(file.id)}/content`, {
    headers: { Accept: 'application/octet-stream' },
    responseType: 'blob',
    signal,
  });
  if (signal.aborted) throw new DOMException('Aborted', 'AbortError');
  if (blob.size !== file.bytes) throw new Error('文件长度校验失败，请刷新后重试或联系管理员');
  if (!globalThis.crypto?.subtle) throw new Error('当前浏览器无法校验文件，请使用受信任的 HTTPS 入口');
  const digest = await crypto.subtle.digest('SHA-256', await blob.arrayBuffer());
  const hash = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, '0')).join('');
  if (signal.aborted) throw new DOMException('Aborted', 'AbortError');
  if (hash !== file.sha256) throw new Error('文件摘要校验失败，请刷新后重试或联系管理员');
  return blob;
}
export function evidenceSize(bytes: number) {
  if (bytes < 1024) return `${bytes} 字节`;
  return bytes < 1048576 ? `${(bytes / 1024).toFixed(1)} KiB` : `${(bytes / 1048576).toFixed(1)} MiB`;
}
