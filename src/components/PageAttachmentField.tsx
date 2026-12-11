import { useEffect, useId, useRef, useState } from 'react';
import { type PageAttachment, uploadPageAttachment } from '../pageAttachments';
import type { PageField } from '../pageSchema';

export function PageAttachmentField({
  field,
  file,
  disabled,
  onChange,
  onBusy,
}: {
  field: PageField;
  file?: PageAttachment;
  disabled: boolean;
  onChange: (file?: PageAttachment) => void;
  onBusy: (key: string, busy: boolean) => void;
}) {
  const id = useId();
  const [error, setError] = useState('');
  const [uploading, setUploading] = useState(false);
  const upload = useRef<AbortController | undefined>(undefined);
  const key = field.key;
  useEffect(
    () => () => {
      if (upload.current) {
        upload.current.abort();
        onBusy(key, false);
      }
    },
    [key, onBusy],
  );

  async function select(next: File) {
    setError('');
    const controller = new AbortController();
    upload.current = controller;
    onBusy(key, true);
    setUploading(true);
    try {
      const attached = await uploadPageAttachment(next, controller.signal);
      if (!controller.signal.aborted) onChange(attached);
    } catch (failure) {
      if (!controller.signal.aborted) setError((failure as Error).message || '附件上传失败');
    } finally {
      if (!controller.signal.aborted) {
        upload.current = undefined;
        onBusy(key, false);
        setUploading(false);
      }
    }
  }

  return (
    <div>
      <label htmlFor={id}>{field.label}</label>
      <input
        id={id}
        type="file"
        accept=".txt,text/plain"
        aria-required={field.required}
        aria-describedby={`${id}-hint`}
        disabled={disabled || uploading || !!file}
        onChange={(event) => {
          const next = event.target.files?.[0];
          event.target.value = '';
          if (next && !disabled && !file && !upload.current) void select(next);
        }}
      />
      <p id={`${id}-hint`} className="muted">
        支持 UTF-8 .txt 文件。提交后，当前任务审批人可在待审期间下载原文。
      </p>
      {uploading && <p role="status">正在上传附件…</p>}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {file && (
        <div className="toolbar">
          <span>
            {file.filename}（{file.bytes} 字节）
          </span>
          <button type="button" className="outline" disabled={disabled} onClick={() => onChange(undefined)}>
            清除选择
          </button>
        </div>
      )}
    </div>
  );
}
