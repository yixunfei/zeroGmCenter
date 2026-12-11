import { useEffect, useRef, useState } from 'react';
import { KeyRound, X } from 'lucide-react';
import { rotateConnectionCredentials } from '../api';
import type { Connection } from '../types';
import { StatusMessage } from '../components/Primitives';

/**
 * Credential rotation entry: the new password is verified against the real data source by the
 * server BEFORE anything is replaced; on failure nothing changes. The old secret is never
 * displayed or re-sent, so this dialog only ever collects a fresh password.
 */
export function CredentialRotateDialog({
  source,
  onClose,
  onRotated,
}: {
  source: Connection;
  onClose: () => void;
  onRotated: (item: Connection) => void;
}) {
  const [password, setPassword] = useState('');
  const [confirm, setConfirm] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const input = useRef<HTMLInputElement>(null);
  useEffect(() => {
    input.current?.focus();
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose]);
  const mismatch = confirm.length > 0 && confirm !== password;
  const submit = async () => {
    if (!password || mismatch) return;
    setBusy(true);
    setError('');
    try {
      const updated = await rotateConnectionCredentials(source, password);
      onRotated(updated);
    } catch (cause) {
      // The server kept the old credentials; surface its real reason and let the user retry.
      setError(cause instanceof Error ? cause.message : '轮换失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <div
      className="dp-dialog-backdrop"
      role="presentation"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
    >
      <section className="dp-dialog" role="dialog" aria-modal="true" aria-labelledby="dp-rotate-title">
        <div className="dp-section-head">
          <div>
            <span className="dp-eyebrow">ROTATE CREDENTIALS</span>
            <h2 id="dp-rotate-title">轮换「{source.name}」的凭据</h2>
          </div>
          <button type="button" aria-label="关闭凭据轮换" onClick={onClose}>
            <X size={20} />
          </button>
        </div>
        <p className="dp-help">
          新密码会先用真实读取验证，验证成功后才替换；验证失败不会修改任何配置。原密码不会回显，也无需输入。
        </p>
        <form
          className="dp-form-grid"
          onSubmit={(event) => {
            event.preventDefault();
            void submit();
          }}
        >
          <label>
            新密码
            <input
              ref={input}
              required
              type="password"
              autoComplete="new-password"
              value={password}
              onChange={(event) => setPassword(event.target.value)}
            />
          </label>
          <label>
            确认新密码
            <input
              required
              type="password"
              autoComplete="new-password"
              value={confirm}
              onChange={(event) => setConfirm(event.target.value)}
            />
          </label>
          {mismatch && <p className="dp-inline-error">两次输入的新密码不一致。</p>}
          <StatusMessage error={error} />
          <div className="dp-actions">
            <button className="primary" type="submit" disabled={busy || !password || mismatch}>
              <KeyRound size={16} />
              {busy ? '正在验证新密码…' : '验证并轮换'}
            </button>
            <button type="button" disabled={busy} onClick={onClose}>
              取消
            </button>
          </div>
        </form>
      </section>
    </div>
  );
}
