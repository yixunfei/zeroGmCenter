import { useCallback, useEffect, useState } from 'react';
import { Check, RefreshCw, X } from 'lucide-react';
import {
  approveApproval,
  getApproval,
  listApprovals,
  rejectApproval,
  type ApprovalRequest,
} from '../operations/approvalsApi';
import { hasAllowedRole, useAuth } from '../auth';
import { Permission } from './Permission';
import { useNotice } from '../notifications';

type Props = { PageTitle: React.ComponentType<{ title: string; desc: string; action?: React.ReactNode }> };
const labels: Record<string, string> = {
  PENDING: '待审批',
  APPROVED: '已通过',
  REJECTED: '已拒绝',
  CANCELLED: '已取消',
};
const statusClass = (status: string) =>
  status === 'APPROVED' ? 'success' : status === 'REJECTED' || status === 'CANCELLED' ? 'danger' : 'warning';
const date = (value?: string) => (value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—');
const submitter = (item: ApprovalRequest) =>
  item.submitterName || item.submitterUsername || item.requesterName || item.operatorName || '—';

export function ApprovalsPage({ PageTitle }: Props) {
  const { user } = useAuth();
  const [status, setStatus] = useState('');
  const [items, setItems] = useState<ApprovalRequest[]>([]);
  const [selected, setSelected] = useState<ApprovalRequest | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState<string | number | null>(null);
  const [comment, setComment] = useState('');
  const notice = useNotice();

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setItems(await listApprovals(status));
    } catch (e: any) {
      notice.error(e, '审批列表加载失败');
    } finally {
      setLoading(false);
    }
  }, [status]);
  useEffect(() => {
    load();
  }, [load]);
  const open = async (item: ApprovalRequest) => {
    setSelected(item);
    setComment(item.reviewComment || '');
    try {
      setSelected(await getApproval(item.id));
    } catch (e: any) {
      notice.error(e, '详情加载失败');
    }
  };
  const review = async (action: 'approve' | 'reject') => {
    if (!selected || busy !== null || (action === 'reject' && !comment.trim())) return;
    setBusy(selected.id);
    try {
      const updated =
        action === 'approve'
          ? await approveApproval(selected.id, comment.trim() || undefined)
          : await rejectApproval(selected.id, comment.trim());
      setItems((rows) => rows.map((row) => (String(row.id) === String(updated.id) ? updated : row)));
      setSelected(updated);
      notice.success(action === 'approve' ? '审批已通过' : '审批已拒绝');
    } catch (e: any) {
      notice.error(e, '审批操作失败');
    } finally {
      setBusy(null);
    }
  };
  const canReview = Boolean(user && hasAllowedRole(user, ['ADMIN', 'APPROVER'])) && selected?.status === 'PENDING';
  const selfReview =
    selected &&
    [selected.submitterUsername, selected.submitterName, selected.requesterName, selected.operatorName]
      .filter(Boolean)
      .some((name) => String(name).toLowerCase() === String(user?.username || '').toLowerCase());
  return (
    <>
      <PageTitle
        title="审批中心"
        desc="查看高风险操作申请并完成双人复核"
        action={
          <button className="outline" onClick={load} disabled={loading}>
            <RefreshCw size={16} />
            刷新
          </button>
        }
      />
      <div className="panel table-panel">
        <div className="toolbar">
          <select aria-label="审批状态筛选" value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="">全部状态</option>
            {Object.entries(labels).map(([key, label]) => (
              <option key={key} value={key}>
                {label}
              </option>
            ))}
          </select>
          <span className="muted" style={{ margin: 'auto 0 auto 4px' }}>
            共 {items.length} 条
          </span>
        </div>
        <div className="table-scroll">
          {loading ? (
            <p className="muted" style={{ padding: 20 }}>
              正在加载审批…
            </p>
          ) : !items.length ? (
            <p className="muted" style={{ padding: 20 }}>
              暂无审批申请
            </p>
          ) : (
            <table>
              <thead>
                <tr>
                  <th>ID</th>
                  <th>操作类型</th>
                  <th>提交人</th>
                  <th>状态</th>
                  <th>提交时间</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {items.map((item) => (
                  <tr key={item.id}>
                    <td>#{item.id}</td>
                    <td>{item.operationKind || '—'}</td>
                    <td>{submitter(item)}</td>
                    <td>
                      <span className={'badge ' + statusClass(item.status)}>{labels[item.status] || item.status}</span>
                    </td>
                    <td>{date(item.createdAt)}</td>
                    <td>
                      <button className="icon-btn" onClick={() => open(item)}>
                        查看详情
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      </div>
      {selected && (
        <div className="drawer approval-detail">
          <button
            className="icon-btn"
            style={{ float: 'right' }}
            onClick={() => setSelected(null)}
            aria-label="关闭详情"
          >
            <X size={18} />
          </button>
          <h2>审批详情 #{selected.id}</h2>
          <div className="detail">
            <div>
              <span>操作类型</span>
              <b>{selected.operationKind || '—'}</b>
            </div>
            <div>
              <span>提交人</span>
              <b>{submitter(selected)}</b>
            </div>
            <div>
              <span>状态</span>
              <b>
                <span className={'badge ' + statusClass(selected.status)}>
                  {labels[selected.status] || selected.status}
                </span>
              </b>
            </div>
            <div>
              <span>提交时间</span>
              <b>{date(selected.createdAt)}</b>
            </div>
            <div>
              <span>审批人</span>
              <b>{selected.approverName || selected.reviewerName || '—'}</b>
            </div>
            <div>
              <span>申请原因</span>
              <b>{selected.reason || '—'}</b>
            </div>
          </div>
          {selected.requestPayload != null && (
            <>
              <h3>请求参数</h3>
              <pre className="json-preview">
                {typeof selected.requestPayload === 'string'
                  ? selected.requestPayload
                  : String(JSON.stringify(selected.requestPayload, null, 2))}
              </pre>
            </>
          )}
          {canReview &&
            (selfReview ? (
              <p className="warning">提交人不能审批自己的申请，请由其他管理员完成复核。</p>
            ) : (
              <>
                <label>
                  审批意见
                  <textarea
                    rows={3}
                    value={comment}
                    onChange={(e) => setComment(e.target.value)}
                    placeholder="请输入审批意见（拒绝时必填）"
                  />
                </label>
                <Permission roles={['ADMIN', 'APPROVER']}>
                  <div className="op-actions">
                    <button className="danger" disabled={busy !== null} onClick={() => review('reject')}>
                      <X size={15} />
                      拒绝
                    </button>
                    <button className="primary" disabled={busy !== null} onClick={() => review('approve')}>
                      <Check size={15} />
                      通过
                    </button>
                  </div>
                </Permission>
              </>
            ))}
        </div>
      )}
    </>
  );
}
