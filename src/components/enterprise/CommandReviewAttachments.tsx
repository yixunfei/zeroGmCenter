import { useCallback, useEffect, useRef, useState } from 'react';
import { StatusMessage } from '../../dataPlatform/components/Primitives';
import { useRemote } from '../../dataPlatform/useRemote';
import { downloadFile } from '../../download';
import { getCommandAttachment, listCommandAttachments, type CommandAttachment } from '../../pageAttachments';

export function CommandReviewAttachments({ id, pending }: { id: string; pending: boolean }) {
  const load = useCallback(() => listCommandAttachments(id), [id]);
  const { value, error: listError, busy, refresh } = useRemote(load);
  const [error, setError] = useState('');
  const [downloading, setDownloading] = useState(false);
  const request = useRef<AbortController | undefined>(undefined);
  useEffect(() => () => request.current?.abort(), []);

  async function download(entry: CommandAttachment) {
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setError('');
    setDownloading(true);
    try {
      const file = await getCommandAttachment(id, entry.field, controller.signal);
      if (!controller.signal.aborted) downloadFile(file, entry.filename);
    } catch (failure) {
      if (!controller.signal.aborted) setError((failure as Error).message);
    } finally {
      if (!controller.signal.aborted) {
        request.current = undefined;
        setDownloading(false);
      }
    }
  }

  if (!busy && !listError && !value?.length) return null;
  return (
    <section aria-label="命令附件">
      <h4>命令附件</h4>
      <StatusMessage busy={busy} error={listError} retry={refresh} />
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {value?.length ? (
        <ul>
          {value.map((entry) => (
            <li key={entry.field}>
              <span>
                {entry.filename}（{entry.bytes} 字节）
              </span>{' '}
              {pending && entry.downloadAvailable && (
                <button
                  type="button"
                  className="outline"
                  aria-label={`下载 ${entry.filename}`}
                  disabled={downloading}
                  onClick={() => void download(entry)}
                >
                  下载原文
                </button>
              )}
            </li>
          ))}
        </ul>
      ) : null}
    </section>
  );
}
