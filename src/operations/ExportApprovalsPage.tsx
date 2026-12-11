import { useEffect, useState, type ComponentType, type ReactNode } from 'react';
import { ChevronLeft, ChevronRight, RefreshCw, X } from 'lucide-react';
import { useAuth } from '../auth';
import { ConditionGroupSummary } from '../dataPlatform/components/ConditionGroupSummary';
import { relativeTimeLabel } from '../dataPlatform/components/relativeTime';
import { aggregationGroupsLabel } from '../dataPlatform/questions/timeBuckets';
import { ExportApprovalActions } from './ExportApprovalActions';
import {
  getExportApprovalDetail,
  isExportApprovalId,
  listPendingExportApprovals,
  type ExportApprovalDetail,
  type FrozenFilter,
  type ExportApprovalVerdict,
  type PendingExportApprovalPage,
} from './exportApprovalsApi';

type Props = { PageTitle: ComponentType<{ title: string; desc: string; action?: ReactNode }> };
type Result<T> = { data?: T; error?: string };
const date = (value: string | null) => (value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—');
const amount = (value: number | null) =>
  value == null ? '—' : Number.isSafeInteger(value) ? value.toLocaleString('zh-CN') : '超出可显示范围';
const states: Record<string, string> = {
  PENDING: '待审批',
  APPROVED: '已通过',
  REJECTED: '已拒绝',
  EXPIRED: '已过期',
  NOT_REQUIRED: '免审',
};

export function ExportApprovalsPage(props: Props) {
  const { user } = useAuth();
  return <ExportApprovalInbox key={JSON.stringify([user?.tenantId, user?.username])} {...props} />;
}

function ExportApprovalInbox({ PageTitle }: Props) {
  const [cursors, setCursors] = useState<(number | null)[]>([null]);
  const [revision, setRevision] = useState(0);
  const [loadedPage, setLoadedPage] = useState<(Result<PendingExportApprovalPage> & { revision: number }) | null>(null);
  const [selected, setSelected] = useState<number | null>(null);
  const [saving, setSaving] = useState(false);
  const [outcome, setOutcome] = useState<string | null>(null);
  const cursor = cursors[cursors.length - 1];
  const page: Result<PendingExportApprovalPage> = loadedPage?.revision === revision ? loadedPage : {};

  useEffect(() => {
    const controller = new AbortController();
    listPendingExportApprovals(cursor, controller.signal)
      .then((data) => {
        if (!controller.signal.aborted) setLoadedPage({ revision, data });
      })
      .catch(() => {
        if (!controller.signal.aborted) setLoadedPage({ revision, error: '待审列表加载失败，请刷新重试。' });
      });
    return () => controller.abort();
  }, [cursor, revision]);

  const load = (next: (number | null)[]) => {
    setSelected(null);
    setCursors(next);
    setRevision((current) => current + 1);
  };
  const next = page.data?.nextAfterId ?? null;
  const reviewed = (verdict: ExportApprovalVerdict) => {
    setSaving(false);
    setOutcome(verdict === 'approve' ? '已通过导出申请。' : '已拒绝导出申请。');
    load([null]);
  };
  return (
    <>
      <PageTitle
        title="导出审批"
        desc="核阅数据集导出的申请与冻结条件"
        action={
          <button
            className="outline"
            disabled={saving}
            onClick={() => {
              setOutcome(null);
              load([null]);
            }}
          >
            <RefreshCw size={16} /> 刷新
          </button>
        }
      />
      {outcome && <p role="status">{outcome}</p>}
      <div className="panel table-panel">
        {page.error ? (
          <p className="warning" role="alert">
            {page.error}
          </p>
        ) : !page.data ? (
          <p className="muted" role="status">
            正在加载待审导出…
          </p>
        ) : page.data.items.length ? (
          <div className="table-scroll">
            <table aria-label="待审导出">
              <thead>
                <tr>
                  <th>申请</th>
                  <th>提交人</th>
                  <th>游戏 ID</th>
                  <th>格式</th>
                  <th>审批截止</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {page.data.items.map((item) => (
                  <tr key={item.id}>
                    <td>{item.questionName || `任务 #${item.id}`}</td>
                    <td>{item.owner}</td>
                    <td>{item.gameId}</td>
                    <td>{item.format || '—'}</td>
                    <td>
                      {item.pendingExpired ? <span className="badge danger">已过期</span> : date(item.pendingExpiresAt)}
                    </td>
                    <td>
                      <button
                        className="outline"
                        disabled={saving || !isExportApprovalId(item.id)}
                        onClick={() => {
                          setOutcome(null);
                          setSelected(item.id);
                        }}
                      >
                        查看详情
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="muted" role="status">
            本页暂无待审导出。
          </p>
        )}
        {(cursors.length > 1 || page.data?.hasMore) && (
          <div className="toolbar" aria-label="待审列表分页">
            <button
              className="outline"
              disabled={saving || cursors.length === 1}
              onClick={() => load(cursors.slice(0, -1))}
            >
              <ChevronLeft size={16} /> 上一页
            </button>
            <button
              className="outline"
              disabled={saving || !page.data?.hasMore || !isExportApprovalId(next) || next === cursor}
              onClick={() => load([...cursors, next])}
            >
              下一页 <ChevronRight size={16} />
            </button>
          </div>
        )}
      </div>
      {selected !== null && (
        <ExportApprovalDrawer
          key={selected}
          id={selected}
          close={() => setSelected(null)}
          saving={saving}
          onBusy={setSaving}
          onDecision={reviewed}
        />
      )}
    </>
  );
}

function ExportApprovalDrawer({
  id,
  close,
  saving,
  onBusy,
  onDecision,
}: {
  id: number;
  close: () => void;
  saving: boolean;
  onBusy: (busy: boolean) => void;
  onDecision: (verdict: ExportApprovalVerdict) => void;
}) {
  const [result, setResult] = useState<Result<ExportApprovalDetail>>({});
  const [revision, setRevision] = useState(0);
  const refresh = () => {
    setResult({});
    setRevision((current) => current + 1);
  };
  useEffect(() => {
    const controller = new AbortController();
    getExportApprovalDetail(id, controller.signal)
      .then((data) => {
        if (!controller.signal.aborted)
          setResult(data.id === id ? { data } : { error: '无法查看该导出详情，请关闭后重试。' });
      })
      .catch(() => {
        if (!controller.signal.aborted) setResult({ error: '无法查看该导出详情，请关闭后重试。' });
      });
    return () => controller.abort();
  }, [id, revision]);

  const { data, error } = result;
  const approval = data?.approval;
  return (
    <section className="drawer approval-detail" aria-label="导出审批详情">
      <button className="icon-btn" style={{ float: 'right' }} onClick={close} disabled={saving} aria-label="关闭详情">
        <X size={18} />
      </button>
      <h2>{data?.name || `导出任务 #${id}`}</h2>
      {error ? (
        <p className="warning" role="alert">
          {error}
        </p>
      ) : !data ? (
        <p className="muted" role="status">
          正在加载详情…
        </p>
      ) : approval ? (
        <>
          <dl className="detail">
            <div>
              <dt>提交人</dt>
              <dd>{data.owner}</dd>
            </div>
            <div>
              <dt>状态</dt>
              <dd>{states[approval.state] || '未知'}</dd>
            </div>
            <div>
              <dt>审批截止</dt>
              <dd>{approval.pendingExpired ? '已过期' : date(approval.pendingExpiresAt)}</dd>
            </div>
            <div>
              <dt>格式</dt>
              <dd>{approval.format || '—'}</dd>
            </div>
            <div>
              <dt>最大行数</dt>
              <dd>{amount(approval.allowedMaxRows)}</dd>
            </div>
            <div>
              <dt>最大字节数</dt>
              <dd>{amount(approval.allowedMaxBytes)}</dd>
            </div>
          </dl>
          {!approval.factsComplete && <p className="warning">该申请的审批事实不完整。</p>}
          {approval.query && (
            <>
              <h3>冻结查询</h3>
              <p>导出字段 {approval.query.fields.join('、') || '—'}</p>
              {approval.query.aggregation && <p>分组 {aggregationGroupsLabel(approval.query.aggregation)}</p>}
              {approval.query.filters.length > 0 && (
                <ul>
                  {approval.query.filters.map((filter, index) => (
                    <li key={index}>{filterText(filter, approval.valuesVisible)}</li>
                  ))}
                </ul>
              )}
              {approval.query.filterGroup && (
                <ConditionGroupSummary
                  group={approval.query.filterGroup}
                  renderFilter={(filter) => filterText(filter, approval.valuesVisible)}
                />
              )}
            </>
          )}
          <ExportApprovalActions detail={data} onBusy={onBusy} onDecision={onDecision} refresh={refresh} />
        </>
      ) : (
        <p className="muted">此任务没有审批信息。</p>
      )}
    </section>
  );
}

function filterText(filter: FrozenFilter, valuesVisible: boolean) {
  if (filter.operator === 'IN_RELATIVE_TIME') {
    const condition = `${filter.field} 相对时间`;
    if (valuesVisible !== true || filter.valueRedacted !== false) return `${condition} 值已隐藏`;
    if (!filter.relativeTime || !filter.bounds) return condition;
    return `${condition} ${relativeTimeLabel(filter.relativeTime)} [${filter.bounds.startInclusive}, ${filter.bounds.endExclusive})`;
  }
  const value =
    valuesVisible === true && filter.valueRedacted === false
      ? (JSON.stringify(filter.candidates ?? filter.value) ?? '—')
      : '值已隐藏';
  return `${filter.field} ${filter.operator} ${value}`;
}
