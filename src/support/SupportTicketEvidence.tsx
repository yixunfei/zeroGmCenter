import { useCallback, useEffect, useRef, useState } from 'react';
import { Download } from 'lucide-react';
import { hasPermission, useAuth } from '../auth';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { downloadFile } from '../download';
import type { TicketSummary } from './supportApi';
import { downloadEvidence, evidenceSize, readEvidence, type SupportEvidence } from './supportEvidenceApi';
import { EvidenceUploadForm } from './EvidenceUploadForm';
import { useSupportRead } from './useSupportRead';

export function SupportTicketEvidence({
  id,
  ticket,
  refresh,
}: {
  id: string;
  ticket?: TicketSummary;
  refresh: () => void;
}) {
  const { user } = useAuth();
  const [cursors, setCursors] = useState(['0']);
  const after = cursors[cursors.length - 1];
  const data = useSupportRead(useCallback((signal) => readEvidence(id, after, signal), [id, after]));
  const [downloading, setDownloading] = useState(false),
    [error, setError] = useState('');
  const request = useRef<AbortController | undefined>(undefined);
  useEffect(() => () => request.current?.abort(), []);
  const reload = () => {
    data.refresh();
    refresh();
  };
  async function download(file: SupportEvidence) {
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setDownloading(true);
    setError('');
    try {
      const blob = await downloadEvidence(id, file, controller.signal);
      if (!controller.signal.aborted) downloadFile(blob, file.filename);
    } catch (failure) {
      if (!controller.signal.aborted) setError((failure as Error).message);
    } finally {
      if (!controller.signal.aborted) {
        request.current = undefined;
        setDownloading(false);
      }
    }
  }
  return (
    <section className="panel support-evidence" aria-label="工单文件证据">
      <div className="toolbar">
        <h2>长期文件证据</h2>
        <button className="outline" disabled={data.busy} onClick={reload}>
          刷新证据
        </button>
      </div>
      <StatusMessage busy={data.busy} error={data.error} retry={data.refresh} />
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {data.value?.items.map((file) => (
        <EvidenceEntry key={file.id} file={file} downloading={downloading} download={() => void download(file)} />
      ))}
      {data.value?.items.length === 0 && <p className="muted">暂无文件证据</p>}
      <div className="toolbar">
        <button
          className="outline"
          disabled={data.busy || cursors.length === 1}
          onClick={() => setCursors((value) => value.slice(0, -1))}
        >
          较新证据
        </button>
        <button
          className="outline"
          disabled={data.busy || !data.value?.nextAfter}
          onClick={() => setCursors((value) => [...value, data.value!.nextAfter!])}
        >
          较早证据
        </button>
      </div>
      {user && hasPermission(user, 'support:write') && (
        <EvidenceUploadForm
          id={id}
          ticket={ticket}
          limits={data.value?.limits}
          refresh={() => {
            setCursors(['0']);
            reload();
          }}
        />
      )}
    </section>
  );
}

function EvidenceEntry({
  file,
  downloading,
  download,
}: {
  file: SupportEvidence;
  downloading: boolean;
  download: () => void;
}) {
  return (
    <article className="support-evidence-entry">
      <div className="toolbar">
        <h3>{file.filename}</h3>
        <span>{evidenceSize(file.bytes)}</span>
        <button
          className="outline support-action"
          aria-label={`下载 ${file.filename}`}
          disabled={downloading}
          onClick={download}
        >
          <Download size={16} />
          下载原文件
        </button>
      </div>
      <p className="support-meta">
        证据 #{file.id} · {file.uploadedBy} · {new Date(file.createdAt).toLocaleString()}
      </p>
      <p className="support-prose">{file.caption}</p>
      <p className="support-evidence-hash">
        SHA-256 <code>{file.sha256}</code>
      </p>
    </article>
  );
}
