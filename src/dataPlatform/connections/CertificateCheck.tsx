import { useState } from 'react';
import { RefreshCw, ShieldAlert, ShieldCheck } from 'lucide-react';
import { connectionCertificate } from '../api';
import type { Connection, ConnectionCertificate } from '../types';
import { StatusMessage } from '../components/Primitives';

const STATUS_LABELS: Record<string, { label: string; tone: string }> = {
  VALID: { label: '有效', tone: 'success' },
  EXPIRING_SOON: { label: '即将到期', tone: 'danger' },
  EXPIRED: { label: '已过期', tone: 'danger' },
  NOT_APPLICABLE: { label: '未启用 TLS', tone: '' },
  UNSUPPORTED: { label: '暂不支持', tone: '' },
  ERROR: { label: '检查失败', tone: 'danger' },
};

/**
 * On-demand TLS certificate expiry check: the certificate is read through a direct TLS handshake
 * only when the user clicks. Trust validation stays with each data connector; this view only
 * reports expiry so administrators can rotate certificates in time.
 */
export function CertificateCheck({ source }: { source: Connection }) {
  const [result, setResult] = useState<ConnectionCertificate | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const run = async () => {
    setBusy(true);
    setError('');
    try {
      setResult(await connectionCertificate(source.id));
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : '无法检查证书');
    } finally {
      setBusy(false);
    }
  };
  const status = result ? STATUS_LABELS[result.status] : null;
  const dangerous = result?.status === 'EXPIRED' || result?.status === 'EXPIRING_SOON';
  return (
    <details className="dp-history dp-certificate-check">
      <summary>TLS 证书到期</summary>
      <p className="dp-help">按需直连端点读取证书信息（不校验信任链）；仅数据库直连 TLS 的连接类型支持。</p>
      <div className="dp-actions">
        <button className="primary" disabled={busy} onClick={() => void run()}>
          {dangerous ? <ShieldAlert size={15} /> : <ShieldCheck size={15} />}
          {busy ? '正在检查…' : '检查证书'}
        </button>
        {result && (
          <button disabled={busy} onClick={() => void run()}>
            <RefreshCw size={15} />
            重新检查
          </button>
        )}
      </div>
      <StatusMessage error={error} />
      {result && (
        <div className={`dp-certificate-result ${dangerous ? 'danger' : ''}`}>
          {status && (
            <p>
              <span className={`dp-badge ${status.tone}`}>{status.label}</span>
              {result.daysRemaining !== null && (
                <span className="dp-certificate-days">剩余 {result.daysRemaining} 天</span>
              )}
            </p>
          )}
          {result.subject && <small>主题：{result.subject}</small>}
          {result.issuer && <small>签发者：{result.issuer}</small>}
          {result.notBefore && result.notAfter && (
            <small>
              有效期：{result.notBefore} 至 {result.notAfter}
            </small>
          )}
          {result.message && <small>{result.message}</small>}
        </div>
      )}
    </details>
  );
}
