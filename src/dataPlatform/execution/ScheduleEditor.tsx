import { useState } from 'react';
import { InputField, StatusMessage } from '../components/Primitives';
import type { Question } from '../questions/types';
import { saveSchedule, type Schedule } from './api';

export function localTime(value: Date) {
  const date = new Date(value.getTime() - value.getTimezoneOffset() * 60_000);
  return date.toISOString().slice(0, 16);
}
export function ScheduleEditor({
  question,
  schedule,
  onSaved,
  onClose,
}: {
  question: Question;
  schedule?: Schedule;
  onSaved: () => void;
  onClose: () => void;
}) {
  const [name, setName] = useState(schedule?.name || `${question.name} · 定时导出`);
  const [interval, setInterval] = useState(schedule?.intervalMinutes || 1440);
  const [first, setFirst] = useState(
    localTime(new Date(Math.max(Date.now() + 300_000, schedule ? Date.parse(schedule.nextRunAt) : 0))),
  );
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const submit = async () => {
    setBusy(true);
    setError('');
    try {
      await saveSchedule(
        {
          name,
          questionId: question.id,
          questionVersion: question.version,
          intervalMinutes: interval,
          enabled: true,
          firstRunAt: new Date(first).toISOString(),
          version: schedule?.version || 0,
        },
        schedule?.id,
      );
      onSaved();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '保存计划失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <form
      className="dq-save-panel"
      onSubmit={(event) => {
        event.preventDefault();
        void submit();
      }}
    >
      <h3>{schedule ? '修改并启用计划' : '创建定时导出'}</h3>
      <p className="dp-help">
        固定「{question.name}」版本 {question.version + 1}。查询或授权变化后需重新校验。每次生成独立
        CSV，错过的时间只补跑一次，同一计划不重叠执行。
      </p>
      <fieldset className="dq-edit-lock" disabled={busy}>
        <InputField label="计划名称">
          <input required maxLength={160} value={name} onChange={(event) => setName(event.target.value)} />
        </InputField>
        <InputField label="执行间隔">
          <select value={interval} onChange={(event) => setInterval(Number(event.target.value))}>
            {[
              [5, '每 5 分钟'],
              [15, '每 15 分钟'],
              [60, '每小时'],
              [360, '每 6 小时'],
              [1440, '每 24 小时'],
              [10080, '每 7 天'],
            ].map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
            {![5, 15, 60, 360, 1440, 10080].includes(interval) && <option value={interval}>每 {interval} 分钟</option>}
          </select>
        </InputField>
        <InputField
          label="首次运行时间"
          hint={`按浏览器时区 ${Intl.DateTimeFormat().resolvedOptions().timeZone} 输入，后续按固定间隔执行。`}
        >
          <input type="datetime-local" required value={first} onChange={(event) => setFirst(event.target.value)} />
        </InputField>
        <div className="dp-actions">
          <button type="submit" className="primary">
            {busy ? '校验中…' : '校验并启用计划'}
          </button>
          <button type="button" onClick={onClose}>
            取消
          </button>
        </div>
      </fieldset>
      <StatusMessage error={error} />
    </form>
  );
}
