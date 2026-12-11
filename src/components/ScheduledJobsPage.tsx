import { useEffect, useState } from 'react';
import {
  listQueryDefinitions,
  type QueryDefinition,
  listCommandDefinitions,
  type CommandDefinition,
} from '../enterpriseApi';
import { listGames, listEnvironments, type PlatformGame, type PlatformEnvironment } from '../platformApi';
import { useNotice } from '../notifications';
import { apiClient } from '../apiClient';

type Job = Record<string, any>;
const unwrap = <T,>(value: any): T => value?.data ?? value;
const presets = [
  { label: '每 5 分钟', cron: '0 */5 * * * *' },
  { label: '每小时', cron: '0 0 * * * *' },
  { label: '每天 09:00', cron: '0 0 9 * * *' },
  { label: '工作日 09:00', cron: '0 0 9 * * MON-FRI' },
];
const empty = {
  jobKey: '',
  name: '',
  taskType: 'QUERY_REFRESH',
  targetRef: '',
  cronExpression: '0 */5 * * * *',
  timezone: 'Asia/Shanghai',
  enabled: true,
  maxRetries: 3,
  notifyOnFailure: false,
  approvalRequired: false,
  idempotent: true,
  gameId: '',
  environmentId: '',
};

export function ScheduledJobsPage() {
  const notice = useNotice();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [commands, setCommands] = useState<CommandDefinition[]>([]);
  const [queries, setQueries] = useState<QueryDefinition[]>([]);
  const [games, setGames] = useState<PlatformGame[]>([]);
  const [environments, setEnvironments] = useState<PlatformEnvironment[]>([]);
  const [form, setForm] = useState<any>(empty);
  const [editing, setEditing] = useState<Job | null>(null);
  const [history, setHistory] = useState<any[]>([]);
  const [busy, setBusy] = useState(false);
  const load = async () => {
    try {
      const [j, c, q, g, e] = await Promise.all([
        apiClient('/api/scheduled-jobs'),
        listCommandDefinitions(),
        listQueryDefinitions(),
        listGames(),
        listEnvironments(),
      ]);
      setJobs(unwrap<Job[]>(j) || []);
      setCommands(c);
      setQueries(q);
      setGames(g);
      setEnvironments(e);
    } catch (e) {
      notice.error(e, '定时任务加载失败');
    }
  };
  useEffect(() => {
    load();
  }, []);
  const set = (key: string, value: any) => setForm((current: any) => ({ ...current, [key]: value }));
  const save = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    try {
      await apiClient(`/api/scheduled-jobs${editing ? `/${editing.id}` : ''}`, {
        method: editing ? 'PUT' : 'POST',
        body: JSON.stringify({
          ...form,
          gameId: form.gameId || null,
          environmentId: form.environmentId || null,
          maxRetries: Number(form.maxRetries),
        }),
      });
      notice.success(editing ? '定时任务已更新' : '定时任务已创建');
      setForm(empty);
      setEditing(null);
      await load();
    } catch (e) {
      notice.error(e, '定时任务保存失败');
    } finally {
      setBusy(false);
    }
  };
  const viewHistory = async (job: Job) => {
    setEditing(job);
    setForm({ ...empty, ...job });
    try {
      setHistory(unwrap<any[]>(await apiClient(`/api/scheduled-jobs/${job.id}/runs`)) || []);
    } catch (e) {
      notice.error(e, '运行历史加载失败');
    }
  };
  const trigger = async (id: number) => {
    try {
      await apiClient(`/api/scheduled-jobs/${id}/run`, { method: 'POST' });
      notice.success('任务已手动触发');
      await load();
    } catch (e) {
      notice.error(e, '任务触发失败');
    }
  };
  const toggle = async (job: Job) => {
    try {
      await apiClient(`/api/scheduled-jobs/${job.id}/enable?enabled=${!job.enabled}`, { method: 'POST' });
      await load();
    } catch (e) {
      notice.error(e, '任务状态更新失败');
    }
  };
  const targetOptions =
    form.taskType === 'COMMAND'
      ? commands.map((x) => ({
          key: x.commandKey,
          label: `${x.name} · ${x.commandKey}`,
          disabled: x.status !== 'PUBLISHED',
        }))
      : queries.map((x) => ({
          key: x.queryKey,
          label: `${x.name} · ${x.queryKey}`,
          disabled: x.status !== 'PUBLISHED',
        }));
  return (
    <>
      <div className="page-title">
        <div>
          <h1>定时任务中心</h1>
          <p>通过表单配置 Cron、时区、重试、告警、审批和幂等策略，无需编写 JSON。</p>
        </div>
        <button className="outline" onClick={load}>
          刷新
        </button>
      </div>
      <div className="grid two">
        <form className="panel config-form" onSubmit={save}>
          <h3>{editing ? '编辑定时任务' : '创建定时任务'}</h3>
          <div className="inline-fields">
            <label>
              任务标识
              <input
                required
                pattern="[a-z0-9][a-z0-9._-]*"
                value={form.jobKey}
                onChange={(e) => set('jobKey', e.target.value)}
                placeholder="daily-player-report"
              />
            </label>
            <label>
              任务名称
              <input
                required
                value={form.name}
                onChange={(e) => set('name', e.target.value)}
                placeholder="每日玩家报表"
              />
            </label>
          </div>
          <label>
            任务类型
            <select
              value={form.taskType}
              onChange={(e) => {
                set('taskType', e.target.value);
                set('targetRef', '');
              }}
            >
              <option value="QUERY_REFRESH">刷新查询</option>
              <option value="EXPORT">生成导出</option>
              <option value="COMMAND">执行命令</option>
            </select>
          </label>
          <label>
            目标配置
            <select required value={form.targetRef} onChange={(e) => set('targetRef', e.target.value)}>
              <option value="">请选择已发布目标</option>
              {targetOptions.map((option) => (
                <option key={option.key} value={option.key} disabled={option.disabled}>
                  {option.label}
                  {option.disabled ? '（未发布）' : ''}
                </option>
              ))}
            </select>
          </label>
          <label>
            Cron 表达式
            <input required value={form.cronExpression} onChange={(e) => set('cronExpression', e.target.value)} />
            <small className="muted">
              支持秒级 Cron；常用预设：
              {presets.map((preset) => (
                <button
                  type="button"
                  className="link-button"
                  key={preset.cron}
                  onClick={() => set('cronExpression', preset.cron)}
                >
                  {preset.label}
                </button>
              ))}
            </small>
          </label>
          <label>
            时区
            <select value={form.timezone} onChange={(e) => set('timezone', e.target.value)}>
              <option>Asia/Shanghai</option>
              <option>UTC</option>
              <option>America/Los_Angeles</option>
              <option>Europe/London</option>
              <option>Asia/Tokyo</option>
            </select>
          </label>
          <div className="inline-fields">
            <label>
              最大重试次数
              <input
                type="number"
                min="0"
                max="20"
                value={form.maxRetries}
                onChange={(e) => set('maxRetries', e.target.value)}
              />
            </label>
            <label>
              游戏作用域
              <select
                value={form.gameId}
                onChange={(e) => {
                  set('gameId', e.target.value);
                  set('environmentId', '');
                }}
              >
                <option value="">租户默认</option>
                {games.map((game) => (
                  <option key={game.id} value={game.id}>
                    {game.name}
                  </option>
                ))}
              </select>
            </label>
          </div>
          <label>
            环境作用域
            <select value={form.environmentId} onChange={(e) => set('environmentId', e.target.value)}>
              <option value="">游戏默认</option>
              {environments
                .filter((environment) => !form.gameId || environment.gameId === Number(form.gameId))
                .map((environment) => (
                  <option key={environment.id} value={environment.id}>
                    {environment.name}
                  </option>
                ))}
            </select>
          </label>
          <div className="schedule-options">
            <label className="checkbox-label">
              <input type="checkbox" checked={form.enabled} onChange={(e) => set('enabled', e.target.checked)} />
              启用任务
            </label>
            <label className="checkbox-label">
              <input
                type="checkbox"
                checked={form.notifyOnFailure}
                onChange={(e) => set('notifyOnFailure', e.target.checked)}
              />
              失败告警
            </label>
            <label className="checkbox-label">
              <input
                type="checkbox"
                checked={form.approvalRequired}
                onChange={(e) => set('approvalRequired', e.target.checked)}
              />
              执行前需要审批
            </label>
            <label className="checkbox-label">
              <input type="checkbox" checked={form.idempotent} onChange={(e) => set('idempotent', e.target.checked)} />
              启用幂等保护
            </label>
          </div>
          <div className="op-actions">
            <button className="primary" disabled={busy}>
              {editing ? '保存修改' : '创建任务'}
            </button>
            {editing && (
              <button
                type="button"
                className="outline"
                onClick={() => {
                  setEditing(null);
                  setForm(empty);
                  setHistory([]);
                }}
              >
                取消编辑
              </button>
            )}
          </div>
        </form>
        <div className="panel table-panel">
          <div className="panel-head">
            <div>
              <h3>任务列表</h3>
              <span>{jobs.length} 个任务 · 调度器按任务时区计算下次运行</span>
            </div>
          </div>
          {!jobs.length ? (
            <div className="empty-state">
              <p>暂无定时任务</p>
              <span className="muted">创建第一个查询刷新、导出或命令任务。</span>
            </div>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>任务</th>
                    <th>目标</th>
                    <th>计划</th>
                    <th>状态</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {jobs.map((job) => (
                    <tr key={job.id}>
                      <td>
                        <b>{job.name}</b>
                        <br />
                        <small>{job.jobKey}</small>
                      </td>
                      <td>
                        {job.taskType}
                        <br />
                        <small>{job.targetRef}</small>
                      </td>
                      <td>
                        <code>{job.cronExpression}</code>
                        <br />
                        <small>{job.timezone}</small>
                        <br />
                        <small>
                          下次：
                          {job.nextRunAt ? new Date(job.nextRunAt).toLocaleString('zh-CN', { hour12: false }) : '—'}
                        </small>
                      </td>
                      <td>
                        <span className={'badge ' + (job.enabled ? 'success' : 'neutral')}>
                          {job.enabled ? '启用' : '停用'}
                        </span>
                        {job.notifyOnFailure && <small> · 告警</small>}
                        {job.approvalRequired && <small> · 审批</small>}
                      </td>
                      <td>
                        <button className="outline" onClick={() => viewHistory(job)}>
                          历史/编辑
                        </button>
                        <button className="outline" onClick={() => trigger(job.id)}>
                          立即运行
                        </button>
                        <button className="outline" onClick={() => toggle(job)}>
                          {job.enabled ? '停用' : '启用'}
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      </div>
      {editing && (
        <div className="panel table-panel schedule-history">
          <div className="panel-head">
            <h3>运行历史：{editing.name}</h3>
            <span>{history.length} 次运行</span>
          </div>
          {history.length ? (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>状态</th>
                    <th>尝试</th>
                    <th>触发方式</th>
                    <th>开始</th>
                    <th>结束</th>
                    <th>错误</th>
                  </tr>
                </thead>
                <tbody>
                  {history.map((run) => (
                    <tr key={run.id}>
                      <td>
                        <span
                          className={
                            'badge ' +
                            (run.status === 'SUCCEEDED' ? 'success' : run.status === 'FAILED' ? 'danger' : 'warning')
                          }
                        >
                          {run.status}
                        </span>
                      </td>
                      <td>{run.attemptCount}</td>
                      <td>{run.triggeredBy}</td>
                      <td>
                        {run.startedAt ? new Date(run.startedAt).toLocaleString('zh-CN', { hour12: false }) : '—'}
                      </td>
                      <td>
                        {run.finishedAt ? new Date(run.finishedAt).toLocaleString('zh-CN', { hour12: false }) : '—'}
                      </td>
                      <td>{run.errorSummary || '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <p className="muted">暂无运行记录</p>
          )}
        </div>
      )}
    </>
  );
}
