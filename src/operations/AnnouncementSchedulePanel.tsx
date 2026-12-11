import { useEffect, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { useNotice } from '../notifications';
import {
  cancelScheduledAnnouncement,
  listScheduledAnnouncements,
  reconcileScheduledAnnouncement,
  withdrawScheduledAnnouncement,
  type ScheduledAnnouncement,
} from './operationsApi';

const statuses: Record<string, { label: string; tone: string }> = {
  SCHEDULED: { label: '待发布', tone: 'warning' },
  DISPATCHING: { label: '投递中', tone: 'warning' },
  PUBLISHED: { label: '已发布', tone: 'success' },
  EXPIRED: { label: '已到期', tone: 'neutral' },
  CANCELLED: { label: '已取消', tone: 'neutral' },
  MANUAL_REVIEW: { label: '待人工核对', tone: 'danger' },
  WITHDRAWN: { label: '已撤回', tone: 'neutral' },
};

const operations = {
  cancel: { request: cancelScheduledAnnouncement, failed: '取消定时公告失败' },
  reconcile: { request: reconcileScheduledAnnouncement, failed: '公告回执查询失败' },
  withdraw: { request: withdrawScheduledAnnouncement, failed: '撤回公告失败' },
};

const displayTime = (value?: string) => (value ? value.replace('T', ' ').replace(/Z$/, '') : '—');

export function AnnouncementSchedulePanel({ refreshKey }: { refreshKey: number }) {
  const [rows, setRows] = useState<ScheduledAnnouncement[]>([]);
  const [revision, setRevision] = useState(0);
  const [loading, setLoading] = useState(true);
  const [pending, setPending] = useState<string>();
  const { error, info, success } = useNotice();

  useEffect(() => {
    const loadingRequest = new AbortController();
    setLoading(true);
    listScheduledAnnouncements(loadingRequest.signal)
      .then((data) => {
        if (!loadingRequest.signal.aborted) setRows(data);
      })
      .catch((failure) => {
        if (!loadingRequest.signal.aborted) error(failure, '定时公告加载失败');
      })
      .finally(() => {
        if (!loadingRequest.signal.aborted) setLoading(false);
      });
    return () => loadingRequest.abort();
  }, [refreshKey, revision, error]);

  const refresh = () => setRevision((value) => value + 1);
  const update = async (row: ScheduledAnnouncement, action: keyof typeof operations) => {
    if (action === 'withdraw' && !window.confirm(`撤回公告「${row.title}」？`)) return;
    setPending(row.deliveryOperationId);
    const operation = operations[action];
    try {
      const { data } = await operation.request(row.deliveryOperationId);
      setRows((current) => current.map((item) => (item.deliveryOperationId === row.deliveryOperationId ? data : item)));
      if (action === 'cancel') success('定时公告已取消');
      else if (data.status === 'WITHDRAWN') success('远端撤回回执已核对');
      else if (data.withdrawalStatus === 'MANUAL_REVIEW') info('远端尚无可核对的撤回回执');
      else if (data.withdrawalStatus === 'DISPATCHING') info('撤回请求已登记');
      else if (data.status === 'MANUAL_REVIEW') info('远端尚无可核对的发布回执');
      else success('远端发布回执已核对');
    } catch (failure) {
      error(failure, operation.failed);
      refresh();
    } finally {
      setPending(undefined);
    }
  };

  return (
    <section className="panel table-panel" aria-labelledby="announcement-schedule-heading">
      <div className="panel-head">
        <h3 id="announcement-schedule-heading">定时公告</h3>
        <button className="outline" onClick={refresh} disabled={loading || Boolean(pending)}>
          <RefreshCw size={15} />
          刷新
        </button>
      </div>
      {loading && (
        <p className="muted" style={{ padding: 20 }}>
          正在加载定时公告…
        </p>
      )}
      {!loading && !rows.length && (
        <p className="muted" style={{ padding: 20 }}>
          暂无定时公告
        </p>
      )}
      {rows.length > 0 && (
        <div className="table-scroll" aria-busy={loading}>
          <table>
            <thead>
              <tr>
                <th>公告</th>
                <th>目标区域</th>
                <th>状态</th>
                <th>计划发布（UTC）</th>
                <th>计划失效（UTC）</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => {
                const status = statuses[row.status] ?? { label: row.status, tone: 'neutral' };
                const reviewWithdrawal = row.withdrawalStatus === 'MANUAL_REVIEW';
                return (
                  <tr key={row.deliveryOperationId}>
                    <td>{row.title}</td>
                    <td>{row.region}</td>
                    <td>
                      <span className={`badge ${status.tone}`}>{status.label}</span>
                      {row.deliveryNote && <div className="muted">{row.deliveryNote}</div>}
                      {row.status === 'MANUAL_REVIEW' && <code>{row.deliveryOperationId}</code>}
                      {row.withdrawalStatus === 'DISPATCHING' && <div className="muted">撤回中</div>}
                      {reviewWithdrawal && (
                        <>
                          <div className="badge danger">撤回待核对</div>
                          <div>
                            <code>{row.withdrawalOperationId}</code>
                          </div>
                        </>
                      )}
                    </td>
                    <td>{displayTime(row.scheduledPublishAt)}</td>
                    <td>{displayTime(row.scheduledExpireAt)}</td>
                    <td>
                      {row.status === 'SCHEDULED' && (
                        <button
                          className="icon-btn danger-text"
                          disabled={loading || Boolean(pending)}
                          onClick={() => update(row, 'cancel')}
                        >
                          {pending === row.deliveryOperationId ? '取消中…' : '取消定时'}
                        </button>
                      )}
                      {(row.status === 'MANUAL_REVIEW' || reviewWithdrawal) && row.receiptLookupAvailable && (
                        <button
                          className="outline"
                          disabled={loading || Boolean(pending)}
                          onClick={() => update(row, 'reconcile')}
                        >
                          {pending === row.deliveryOperationId ? '正在核对…' : '核对回执'}
                        </button>
                      )}
                      {row.status === 'PUBLISHED' && row.withdrawalAvailable && !row.withdrawalStatus && (
                        <button
                          className="icon-btn danger-text"
                          disabled={loading || Boolean(pending)}
                          onClick={() => update(row, 'withdraw')}
                        >
                          {pending === row.deliveryOperationId ? '正在撤回…' : '撤回公告'}
                        </button>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
