import { useEffect, useRef, useState, type FormEvent } from 'react';
import type { ApiError } from '../apiClient';
import { InputField } from '../dataPlatform/components/Primitives';
import { ticketRequestKey, type TicketSummary } from './supportApi';
import { evidenceSize, uploadEvidence, type EvidenceForm, type EvidenceLimits } from './supportEvidenceApi';

function useEvidenceUpload(
  id: string,
  ticket: TicketSummary | undefined,
  limits: EvidenceLimits | undefined,
  refresh: () => void,
) {
  const [file, setFile] = useState<File | null>(null),
    [caption, setCaption] = useState('');
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const input = useRef<HTMLInputElement>(null);
  const request = useRef<AbortController | undefined>(undefined);
  const pending = useRef<{ file: File; caption: string; key: string; form: EvidenceForm } | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!ticket || !limits || !file || !caption.trim() || request.current) return;
    const retrying = pending.current?.file === file && pending.current.caption === caption.trim();
    if (file.size === 0 || (!retrying && file.size > limits.maxFileBytes)) {
      setError(`请选择非空且不超过 ${evidenceSize(limits.maxFileBytes)} 的文件`);
      return;
    }
    if (pending.current?.file !== file || pending.current.caption !== caption.trim())
      pending.current = {
        file,
        caption: caption.trim(),
        key: ticketRequestKey(),
        form: { expectedVersion: ticket.version, caption: caption.trim() },
      };
    const controller = new AbortController();
    request.current = controller;
    setBusy(true);
    setError('');
    try {
      await uploadEvidence(id, file, pending.current.form, pending.current.key, controller.signal);
      if (controller.signal.aborted) return;
      pending.current = null;
      setFile(null);
      setCaption('');
      if (input.current) input.current.value = '';
      refresh();
    } catch (failure) {
      if (controller.signal.aborted) return;
      const error = failure as ApiError;
      setError(error.message || '证据上传失败');
      if (error.status === 409) {
        pending.current = null;
        refresh();
      }
    } finally {
      if (!controller.signal.aborted) {
        request.current = undefined;
        setBusy(false);
      }
    }
  }
  return { file, setFile, caption, setCaption, busy, error, input, submit };
}

export function EvidenceUploadForm({
  id,
  ticket,
  limits,
  refresh,
}: {
  id: string;
  ticket?: TicketSummary;
  limits?: EvidenceLimits;
  refresh: () => void;
}) {
  const form = useEvidenceUpload(id, ticket, limits, refresh);
  return (
    <form className="support-form" onSubmit={form.submit}>
      <h3>上传原文件</h3>
      <p className="muted">文件随工单长期保留，本租户有权查看工单的人可下载；请确认选择的文件和说明。</p>
      {limits && (
        <p className="muted">
          单文件上限 {evidenceSize(limits.maxFileBytes)}；每工单最多 {limits.maxFilesPerTicket} 份、
          {evidenceSize(limits.maxTicketBytes)}；租户共 {evidenceSize(limits.maxTenantBytes)}。达到上限时请联系管理员。
        </p>
      )}
      <InputField label="证据文件">
        <input
          aria-label="证据文件"
          type="file"
          required
          ref={form.input}
          disabled={form.busy || !limits}
          onChange={(event) => form.setFile(event.target.files?.[0] ?? null)}
        />
      </InputField>
      <InputField label="证据说明">
        <textarea
          aria-label="证据说明"
          required
          rows={3}
          maxLength={500}
          value={form.caption}
          disabled={form.busy}
          onChange={(event) => form.setCaption(event.target.value)}
        />
      </InputField>
      {form.error && (
        <p className="error" role="alert">
          {form.error}
        </p>
      )}
      <button className="primary" disabled={form.busy || !ticket || !limits}>
        {form.busy ? '正在上传…' : '保存文件证据'}
      </button>
    </form>
  );
}
