import { useEffect, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { useNotice } from '../notifications';
import { cancelScheduledMail, listMailRecords, type MailRecord } from './operationsApi';

function scheduledMailLabel(instant: string | undefined, timezone: string | undefined) {
  if (!instant) return '—';
  const time = new Date(instant);
  if (Number.isNaN(time.valueOf())) return '—';
  try {
    return time.toLocaleString('zh-CN', { hour12: false, timeZone: timezone || 'UTC', timeZoneName: 'shortOffset' });
  } catch {
    return time.toISOString();
  }
}

export function MailSchedulePanel() {
  const [rows, setRows] = useState<MailRecord[]>([]);
  const [loading, setLoading] = useState(true);
  const [cancelling, setCancelling] = useState<string | number | null>(null);
  const notice = useNotice();
  const load = () => {
    setLoading(true);
    listMailRecords()
      .then(setRows)
      .catch((e) => notice.error(e, '邮件列表加载失败'))
      .finally(() => setLoading(false));
  };
  useEffect(() => {
    load();
  }, []);
  const cancel = async (id: string | number) => {
    setCancelling(id);
    try {
      const response: any = await cancelScheduledMail(id);
      const updated = response?.data ?? response;
      setRows((current) =>
        current.map((row) =>
          String(row.id) === String(id) ? { ...row, ...updated, status: updated?.status || 'CANCELLED' } : row,
        ),
      );
      notice.success('定时邮件已取消');
    } catch (e: any) {
      notice.error(e, '取消定时邮件失败');
    } finally {
      setCancelling(null);
    }
  };
  const statusLabel = (status?: string) =>
    ({
      DRAFT: '草稿',
      SCHEDULED: '已定时',
      QUEUED: '排队中',
      SENDING: '发送中',
      DISPATCHING: '投递中',
      MANUAL_REVIEW: '待核对',
      SENT: '已发送',
      CANCELLED: '已取消',
      FAILED: '失败',
    })[status || ''] ||
    status ||
    '—';
  const statusClass = (status?: string) =>
    status === 'FAILED'
      ? 'danger'
      : status === 'SENT'
        ? 'success'
        : status === 'SCHEDULED' || status === 'DISPATCHING' || status === 'MANUAL_REVIEW'
          ? 'warning'
          : 'neutral';
  return (
    <div className="panel table-panel mail-schedule">
      <div className="panel-head">
        <div>
          <h3>邮件草稿与定时发送</h3>
          <span>追踪排程状态、时区和重试次数</span>
        </div>
        <button className="outline" onClick={load} disabled={loading}>
          <RefreshCw size={15} />
          刷新
        </button>
      </div>
      {loading ? (
        <p className="muted" style={{ padding: 20 }}>
          正在加载邮件状态…
        </p>
      ) : !rows.length ? (
        <p className="muted" style={{ padding: 20 }}>
          暂无草稿或定时邮件
        </p>
      ) : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>邮件</th>
                <th>状态</th>
                <th>定时发送</th>
                <th>时区</th>
                <th>重试</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.id}>
                  <td>{row.title || '—'}</td>
                  <td>
                    <span className={'badge ' + statusClass(row.status)}>{statusLabel(row.status)}</span>
                    {row.status === 'MANUAL_REVIEW' && row.idempotencyKey && (
                      <div className="muted">
                        投递请求标识 <code>{row.idempotencyKey}</code>
                      </div>
                    )}
                  </td>
                  <td>{scheduledMailLabel(row.scheduledAt, row.timezone)}</td>
                  <td>{row.timezone || 'UTC'}</td>
                  <td>{row.retryCount ?? row.retry ?? 0}</td>
                  <td>
                    {row.status === 'SCHEDULED' && (
                      <button
                        className="icon-btn danger-text"
                        disabled={cancelling === row.id}
                        onClick={() => cancel(row.id)}
                      >
                        {cancelling === row.id ? '取消中…' : '取消定时'}
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
