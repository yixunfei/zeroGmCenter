import { useCallback, useState } from 'react';
import { Pause, Pencil, Play, RefreshCw, Trash2 } from 'lucide-react';
import { useNotice } from '../../notifications';
import { EmptyState, StatusMessage } from '../components/Primitives';
import { useRemote } from '../useRemote';
import { getQuestion } from '../questions/api';
import { deleteSchedule, listSchedules, pauseSchedule, triggerSchedule, type Schedule } from './api';
import { ScheduleEditor } from './ScheduleEditor';

export function SchedulesPanel({ game, canManage }: { game: number; canManage: boolean }) {
  const remote = useRemote(useCallback(() => listSchedules(game), [game]));
  const [editing, setEditing] = useState<Schedule>();
  return (
    <section className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>我的定时计划</h2>
          <p>以创建者当前权限执行。修改查询后，请在这里重新校验计划版本。</p>
        </div>
        <button aria-label="刷新定时计划" onClick={remote.refresh}>
          <RefreshCw size={17} />
        </button>
      </div>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {editing && (
        <ScheduleEditLoader
          key={`${editing.id}:${editing.version}`}
          schedule={editing}
          onClose={() => setEditing(undefined)}
          onSaved={() => {
            setEditing(undefined);
            remote.refresh();
          }}
        />
      )}
      <div className="dq-job-grid">
        {remote.value?.map((schedule) => (
          <ScheduleCard
            key={`${schedule.id}:${schedule.version}`}
            schedule={schedule}
            canManage={canManage}
            onEdit={() => setEditing(schedule)}
            onChanged={remote.refresh}
          />
        ))}
      </div>
      {!remote.busy && !remote.value?.length && (
        <EmptyState title="还没有定时计划">打开保存的查询，点击「创建定时导出」，用表单选择运行时间和频率。</EmptyState>
      )}
    </section>
  );
}
function ScheduleEditLoader({
  schedule,
  onSaved,
  onClose,
}: {
  schedule: Schedule;
  onSaved: () => void;
  onClose: () => void;
}) {
  const remote = useRemote(useCallback(() => getQuestion(schedule.questionId), [schedule.questionId]));
  return (
    <>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {remote.error && <button onClick={onClose}>关闭编辑</button>}
      {remote.value && (
        <ScheduleEditor question={remote.value} schedule={schedule} onSaved={onSaved} onClose={onClose} />
      )}
    </>
  );
}
function ScheduleCard({
  schedule,
  canManage,
  onEdit,
  onChanged,
}: {
  schedule: Schedule;
  canManage: boolean;
  onEdit: () => void;
  onChanged: () => void;
}) {
  const [busy, setBusy] = useState(false),
    [confirmDelete, setConfirmDelete] = useState(false);
  const notice = useNotice();
  const mutate = async (action: () => Promise<unknown>) => {
    setBusy(true);
    try {
      await action();
      onChanged();
    } catch (error) {
      notice.error(error);
    } finally {
      setBusy(false);
    }
  };
  return (
    <article className="dq-job-card">
      <div className="dp-section-head">
        <h3>{schedule.name}</h3>
        <span className="dp-badge">{schedule.enabled ? '已启用' : '已暂停'}</span>
      </div>
      <p>
        每 {schedule.intervalMinutes} 分钟 · 固定查询版本 {schedule.questionVersion + 1}
      </p>
      <p className="dp-help">
        {schedule.enabled ? `下次运行：${new Date(schedule.nextRunAt).toLocaleString()}` : '重新校验并保存后可恢复执行'}
      </p>
      {schedule.lastRunAt && (
        <p className="dp-help">
          最近触发：{new Date(schedule.lastRunAt).toLocaleString()} · 运行历史见上方计划 #{schedule.id} 的导出任务
        </p>
      )}
      {schedule.failure && (
        <p role="alert" className="dp-error">
          {schedule.failure}
        </p>
      )}
      {canManage && (
        <div className="dp-actions">
          <button disabled={busy} onClick={() => void mutate(() => triggerSchedule(schedule, crypto.randomUUID()))}>
            <Play size={15} />
            立即运行
          </button>
          <button disabled={busy} onClick={onEdit}>
            <Pencil size={15} />
            修改与校验
          </button>
          {schedule.enabled && (
            <button disabled={busy} onClick={() => void mutate(() => pauseSchedule(schedule))}>
              <Pause size={15} />
              暂停计划
            </button>
          )}
          {!confirmDelete ? (
            <button disabled={busy} onClick={() => setConfirmDelete(true)}>
              <Trash2 size={15} />
              删除计划
            </button>
          ) : (
            <>
              <span>确认删除计划？历史结果会保留。</span>
              <button disabled={busy} onClick={() => void mutate(() => deleteSchedule(schedule))}>
                确认删除计划
              </button>
              <button disabled={busy} onClick={() => setConfirmDelete(false)}>
                保留计划
              </button>
            </>
          )}
        </div>
      )}
    </article>
  );
}
