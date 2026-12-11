import { useCallback, useEffect, useState } from 'react';
import { Download, RefreshCw, X } from 'lucide-react';
import { useScope } from '../../scope';
import { hasPermission, useAuth } from '../../auth';
import { useNotice } from '../../notifications';
import { downloadText } from '../../download';
import { EmptyState, StatusMessage } from '../components/Primitives';
import { useRemote } from '../useRemote';
import { cancelJob, exportContent, exportMediaTypes, listJobs, type Job } from './api';
import { SchedulesPanel } from './SchedulesPanel';

export const statusLabels: Record<string, string> = {
  QUEUED: '等待执行',
  RUNNING: '正在导出',
  SUCCEEDED: '完整导出成功',
  FAILED: '执行失败',
  CANCELLED: '已取消',
  EXPIRED: '文件已过期',
};
export function ExecutionWorkspace({ focus = 'exports' }: { focus?: 'exports' | 'schedules' }) {
  const { gameId, environmentId } = useScope();
  const { user } = useAuth();
  if (!gameId) return <EmptyState title="选择一个游戏项目">在此管理自己的数据导出和定时计划。</EmptyState>;
  if (!user || !hasPermission(user, 'export:download'))
    return <EmptyState title="需要导出查看权限">请联系管理员授予导出下载权限。</EmptyState>;
  const schedules = hasPermission(user, 'export:request') ? (
    <SchedulesPanel game={gameId} canManage={hasPermission(user, 'query:manage')} />
  ) : null;
  return (
    <div key={`${gameId}:${environmentId}`}>
      {focus === 'schedules' && schedules}
      <JobsPanel game={gameId} />
      {focus === 'exports' && schedules}
    </div>
  );
}
function JobsPanel({ game }: { game: number }) {
  const [page, setPage] = useState(0);
  const remote = useRemote(useCallback(() => listJobs(game, page), [game, page]));
  const pending = remote.value?.items.some((job) => ['QUEUED', 'RUNNING'].includes(job.status));
  useEffect(() => {
    if (!pending) return;
    const timer = setTimeout(remote.refresh, 5000);
    return () => clearTimeout(timer);
  }, [pending, remote.value, remote.refresh]);
  return (
    <section className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>我的导出任务</h2>
          <p>结果来自完整查询。执行失败或超限的任务不会提供部分文件。</p>
        </div>
        <button aria-label="刷新导出任务" onClick={remote.refresh}>
          <RefreshCw size={17} />
        </button>
      </div>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      <div className="dq-job-grid">
        {remote.value?.items.map((job) => (
          <JobCard key={job.id} job={job} onChanged={remote.refresh} />
        ))}
      </div>
      {!remote.busy && remote.value?.items.length === 0 && (
        <EmptyState title="还没有导出任务">在查询库打开保存的查询，点击「导出完整结果」。</EmptyState>
      )}
      <div className="dp-actions">
        <button disabled={page === 0 || remote.busy} onClick={() => setPage(page - 1)}>
          上一页任务
        </button>
        <span>第 {page + 1} 页</span>
        <button disabled={!remote.value?.hasMore || remote.busy} onClick={() => setPage(page + 1)}>
          下一页任务
        </button>
      </div>
    </section>
  );
}
function JobCard({ job, onChanged }: { job: Job; onChanged: () => void }) {
  const [busy, setBusy] = useState(false);
  const notice = useNotice();
  const format = job.format === 'JSON' ? 'JSON' : 'CSV';
  const action = async (download: boolean) => {
    setBusy(true);
    try {
      if (download)
        downloadText(
          await exportContent(job.id, format),
          `dataset-export-${job.id}.${format.toLowerCase()}`,
          exportMediaTypes[format],
        );
      else {
        await cancelJob(job.id);
        onChanged();
      }
    } catch (error) {
      notice.error(error);
    } finally {
      setBusy(false);
    }
  };
  const downloadable = job.status === 'SUCCEEDED' && !!job.expiresAt && Date.parse(job.expiresAt) > Date.now();
  return (
    <article className="dq-job-card">
      <div className="dp-section-head">
        <h3>{job.name}</h3>
        <span className={`dp-badge ${job.status === 'FAILED' ? 'warning' : ''}`}>
          {job.status === 'QUEUED' && job.approvalState === 'PENDING'
            ? '等待审批'
            : statusLabels[job.status] || job.status}
        </span>
      </div>
      <p className="dp-help">
        任务 #{job.id}
        {job.scheduleId && ` · 计划 #${job.scheduleId}`} · {new Date(job.createdAt).toLocaleString()}
      </p>
      <p>
        {job.rowCount.toLocaleString()} 行 · {(job.byteCount / 1_000_000).toFixed(2)} MB · 第 {job.attempts} 次执行
      </p>
      {job.consistency && <p className="dp-help">{job.consistency}</p>}
      {job.failure && (
        <p className="dp-error" role="alert">
          {job.failure}
        </p>
      )}
      {job.expiresAt && <p className="dp-help">文件到期：{new Date(job.expiresAt).toLocaleString()}</p>}
      <div className="dp-actions">
        {downloadable && (
          <button disabled={busy} onClick={() => void action(true)}>
            <Download size={15} />
            {busy ? '下载中…' : `下载 ${format}`}
          </button>
        )}
        {['QUEUED', 'RUNNING'].includes(job.status) && (
          <button disabled={busy} onClick={() => void action(false)}>
            <X size={15} />
            取消任务
          </button>
        )}
      </div>
    </article>
  );
}
