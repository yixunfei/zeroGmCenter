import { useState, useCallback } from 'react';
import { CalendarClock, Download } from 'lucide-react';
import { hasPermission, useAuth } from '../../auth';
import { StatusMessage } from '../components/Primitives';
import { useRemote } from '../useRemote';
import type { Question } from '../questions/types';
import { useWriteRequestKey } from '../questions/useWriteRequestKey';
import { formatGroupLabel } from '../questions/resultViews';
import { executionLimits, exportQuery, type ExportFormat } from './api';
import { ScheduleEditor } from './ScheduleEditor';

export function QuestionExecutionPanel({
  question,
  parameters,
  requiresRun,
}: {
  question: Question;
  parameters?: Record<string, unknown>;
  requiresRun?: boolean;
}) {
  return (
    <PermittedExecutionPanel
      question={question}
      scheduleQuestion={question}
      parameters={parameters}
      requiresRun={requiresRun}
    />
  );
}

export function SavedQuestionExportPanel({ question }: { question: Pick<Question, 'id' | 'version'> }) {
  return <PermittedExecutionPanel question={question} />;
}

function PermittedExecutionPanel({
  question,
  scheduleQuestion,
  parameters,
  requiresRun,
}: {
  question: Pick<Question, 'id' | 'version'>;
  scheduleQuestion?: Question;
  parameters?: Record<string, unknown>;
  requiresRun?: boolean;
}) {
  const { user } = useAuth();
  return user && hasPermission(user, 'export:request') ? (
    <AuthorizedExecutionPanel
      key={`${question.id}:${question.version}`}
      question={question}
      label={scheduleQuestion ? '完整导出与定时计划' : '保存查询导出'}
      scheduleQuestion={hasPermission(user, 'query:manage') ? scheduleQuestion : undefined}
      parameters={parameters}
      requiresRun={requiresRun}
    />
  ) : null;
}
function AuthorizedExecutionPanel({
  question,
  scheduleQuestion,
  label,
  parameters,
  requiresRun,
}: {
  question: Pick<Question, 'id' | 'version'>;
  scheduleQuestion?: Question;
  label: string;
  parameters?: Record<string, unknown>;
  requiresRun?: boolean;
}) {
  const [busy, setBusy] = useState(false),
    [schedule, setSchedule] = useState(false);
  const [message, setMessage] = useState(''),
    [error, setError] = useState('');
  const [format, setFormat] = useState<ExportFormat>('CSV');
  const [requestedRows, setRequestedRows] = useState('');
  const [reuseParameters, setReuseParameters] = useState(true);
  const { keyOf, clear } = useWriteRequestKey();
  const limits = useRemote(useCallback(executionLimits, []));
  const usedParameters = reuseParameters && parameters && Object.keys(parameters).length ? parameters : undefined;
  const requestedMaxRows = requestedRows ? Number(requestedRows) : undefined;
  const invalidBudget =
    requestedMaxRows !== undefined &&
    (!Number.isSafeInteger(requestedMaxRows) ||
      requestedMaxRows < 1 ||
      (limits.value && requestedMaxRows > limits.value.rows));
  const create = async () => {
    setBusy(true);
    setError('');
    setMessage('');
    try {
      const options = requestedMaxRows || usedParameters ? { requestedMaxRows, parameters: usedParameters } : undefined;
      const payload = [format, options];
      const key = keyOf(payload);
      const job = options
        ? await exportQuery(question.id, question.version, key, format, options)
        : await exportQuery(question.id, question.version, key, format);
      setMessage(
        job.status === 'QUEUED' && job.approvalState === 'PENDING'
          ? `导出任务 #${job.id} 已提交，等待审批。可在「导出与计划」查看状态。`
          : `已创建导出任务 #${job.id}。在「导出与计划」中查看进度、取消或下载。`,
      );
      clear(payload);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '创建导出失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="dq-execution-actions" aria-label={label}>
      <div className="dp-actions">
        <label>
          导出格式
          <select
            value={format}
            disabled={busy || schedule}
            onChange={(event) => setFormat(event.target.value === 'JSON' ? 'JSON' : 'CSV')}
          >
            <option value="CSV">CSV</option>
            <option value="JSON">JSON</option>
          </select>
        </label>
        <label>
          导出行数上限
          <input
            type="number"
            min={1}
            max={limits.value?.rows}
            step={1}
            value={requestedRows}
            disabled={busy || schedule}
            placeholder="使用平台上限"
            onChange={(event) => setRequestedRows(event.target.value)}
          />
        </label>
        <button disabled={busy || schedule || invalidBudget || requiresRun} onClick={() => void create()}>
          <Download size={16} />
          {busy ? '创建中…' : '导出完整结果'}
        </button>
        {scheduleQuestion && (
          <button disabled={busy || schedule} onClick={() => setSchedule(true)}>
            <CalendarClock size={16} />
            创建定时导出
          </button>
        )}
      </div>
      <p className="dp-help">查询版本 {question.version + 1} · 使用保存的业务范围</p>
      {requiresRun && (
        <p className="dp-help" role="status">
          当前运行参数不可用于导出。重新运行查询后可导出。
        </p>
      )}
      {parameters && !!Object.keys(parameters).length && (
        <label className="dp-check">
          <input
            type="checkbox"
            checked={reuseParameters}
            disabled={busy || schedule}
            onChange={(event) => setReuseParameters(event.target.checked)}
          />
          使用本次运行参数{' '}
          {Object.entries(parameters)
            .map(([name, value]) => `${name} = ${formatGroupLabel(value, 'STRING')}`)
            .join(' · ')}
        </label>
      )}
      {invalidBudget && <StatusMessage error="导出行数上限必须为平台允许范围内的正整数。" />}
      {limits.value && (
        <p className="dp-help">
          单次最多 {limits.value.rows.toLocaleString()} 行、{Math.round(limits.value.bytes / 1_000_000)}{' '}
          MB；超限会失败。文件保留 {Math.round(limits.value.retentionSeconds / 3600)} 小时，下载时重新检查权限。
        </p>
      )}
      <StatusMessage error={error} />
      {message && (
        <p className="dp-success" role="status">
          {message}
        </p>
      )}
      {schedule && scheduleQuestion && (
        <ScheduleEditor
          question={scheduleQuestion}
          onClose={() => setSchedule(false)}
          onSaved={() => {
            setSchedule(false);
            setMessage('定时导出已启用，可在「导出与计划」中管理。');
          }}
        />
      )}
    </section>
  );
}
