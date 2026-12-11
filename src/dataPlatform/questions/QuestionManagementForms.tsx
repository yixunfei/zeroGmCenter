import { useCallback, useState } from 'react';
import { InputField, StatusMessage } from '../components/Primitives';
import { useRemote } from '../useRemote';
import { changeQuestionSharing, copyQuestion, questionTeams } from './api';
import { QuestionSharingFields } from './QuestionMetadataFields';
import type { ManagedQuestion, Question } from './types';
import { useWriteRequestKey } from './useWriteRequestKey';

export function CopyQuestionForm({
  question,
  onCopied,
  onClose,
}: {
  question: Question;
  onCopied: (id: number) => void;
  onClose: () => void;
}) {
  const [name, setName] = useState(() => `${question.name.slice(0, 154)}（副本）`);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const { keyOf } = useWriteRequestKey();
  const submit = async () => {
    if (busy || !name.trim()) return;
    setBusy(true);
    setError('');
    try {
      const body = { version: question.version, name: name.trim() };
      const copy = await copyQuestion(question.id, body, keyOf(body));
      onCopied(copy.id);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '复制查询失败');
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
      <fieldset className="dq-edit-lock" disabled={busy}>
        <legend>另存私人副本</legend>
        <InputField label="查询名称">
          <input required maxLength={160} value={name} onChange={(event) => setName(event.target.value)} />
        </InputField>
        <StatusMessage error={error} />
        <div className="dp-actions">
          <button type="submit" className="primary" disabled={!name.trim()}>
            {busy ? '正在复制…' : '创建私人副本'}
          </button>
          <button type="button" onClick={onClose}>
            取消复制
          </button>
        </div>
      </fieldset>
    </form>
  );
}

export function QuestionSharingForm({
  entry,
  onSaved,
  onClose,
}: {
  entry: ManagedQuestion;
  onSaved: () => void;
  onClose: () => void;
}) {
  const [sharing, setSharing] = useState({ visibility: entry.summary.visibility, teamId: entry.teamId });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const teams = useRemote(
    useCallback(() => (entry.question ? questionTeams(entry.gameId) : Promise.resolve([])), [entry]),
  );
  const submit = async () => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const next = entry.question ? sharing : { visibility: 'PRIVATE' as const, teamId: null };
      await changeQuestionSharing(entry.summary.id, { version: entry.summary.version, ...next });
      onSaved();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '更新共享范围失败');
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
      <fieldset className="dq-edit-lock" disabled={busy}>
        <legend>管理共享</legend>
        {entry.question ? (
          <>
            <QuestionSharingFields value={sharing} onChange={setSharing} teams={teams.value ?? []} />
            <p className="dp-help">成员仍需当前数据集、范围及字段权限才能查看配置并运行。</p>
            {sharing.visibility === 'TEAM' && (
              <StatusMessage busy={teams.busy} error={teams.error} retry={teams.refresh} />
            )}
          </>
        ) : (
          <p>撤销共享后，仅自己和平台管理员可见。</p>
        )}
        <StatusMessage error={error} />
        <div className="dp-actions">
          <button
            type="submit"
            className="primary"
            disabled={!!entry.question && sharing.visibility === 'TEAM' && !sharing.teamId}
          >
            {entry.question ? '更新共享范围' : '撤销共享'}
          </button>
          <button type="button" onClick={onClose}>
            关闭共享设置
          </button>
        </div>
      </fieldset>
    </form>
  );
}
