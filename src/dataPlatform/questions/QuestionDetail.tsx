import { useCallback, useRef, useState } from 'react';
import { Star } from 'lucide-react';
import { useNotice } from '../../notifications';
import { useRemote } from '../useRemote';
import { StatusMessage } from '../components/Primitives';
import { QueryResults } from './QueryResults';
import {
  deleteQuestion,
  drilldownQuestion,
  favoriteQuestion,
  getManagedQuestion,
  saveQuestionVisualization,
  shareQuestionVisualization,
} from './api';
import { PlanSummary } from './PlanSummary';
import { useQueryRun } from './useQueryRun';
import { QuestionActions } from './QuestionActions';
import { SavedQueryEditor } from './SavedQueryEditor';
import { QueryConfiguration } from './QueryConfiguration';
import type { ManagedQuestion, Question } from './types';
import { QuestionExecutionPanel } from '../execution/QuestionExecutionPanel';
import { QuestionRequestPanel } from './QuestionRequestPanel';
import { CopyQuestionForm, QuestionSharingForm } from './QuestionManagementForms';
import { QuestionDeleteAction } from './QuestionDeleteAction';

type DetailProps = { onChanged: () => void; onDeleted: () => void; onCopySaved: (id: number) => void };
export function QuestionDetail({
  id,
  onChanged,
  onDeleted,
  onCopySaved,
}: Omit<DetailProps, 'onDeleted'> & { id: number; onDeleted: (hadFocus: boolean) => void }) {
  const detail = useRef<HTMLElement>(null);
  const remote = useRemote(useCallback(() => getManagedQuestion(id), [id]));
  const notice = useNotice();
  const entry = remote.value;
  const refresh = () => {
    if (detail.current) remote.refresh();
    onChanged();
  };
  const finishDeletion = () => {
    const currentDetail = detail.current;
    if (!currentDetail) {
      onChanged();
      return;
    }
    onDeleted(currentDetail.contains(currentDetail.ownerDocument.activeElement));
  };
  const finishCopy = (copyId: number) => {
    if (!detail.current) {
      onChanged();
      notice.success('查询副本已保存');
      return;
    }
    onCopySaved(copyId);
    notice.success('已打开新保存的副本');
  };
  return (
    <section className="dq-detail" ref={detail}>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {entry?.question && (
        <QuestionBody
          key={`${id}:${entry.summary.version}`}
          question={entry.question}
          entry={entry}
          onChanged={refresh}
          onDeleted={finishDeletion}
          onCopySaved={finishCopy}
        />
      )}
      {entry && !entry.question && <UnavailableQuestion entry={entry} onChanged={refresh} onDeleted={finishDeletion} />}
    </section>
  );
}
function QuestionBody({
  question,
  entry,
  onChanged,
  onDeleted,
  onCopySaved,
}: DetailProps & { question: Question; entry: ManagedQuestion }) {
  const [mode, setMode] = useState<'view' | 'edit' | 'copy' | 'share'>('view');
  const [actionBusy, setActionBusy] = useState(false);
  // Visualization saves keep the question row untouched (no version bump), so this body never
  // remounts for them; track the latest preferences locally instead of refreshing the whole
  // question, which would drop the run result the user is currently looking at.
  const [personalView, setPersonalView] = useState(question.visualization);
  const [sharedView, setSharedView] = useState(question.sharedVisualization);
  const execution = useQueryRun(JSON.stringify([question.id, question.version, mode]));
  const notice = useNotice();
  const mutate = async (action: () => Promise<void>, after: () => void) => {
    setActionBusy(true);
    try {
      await action();
      after();
    } catch (error) {
      notice.error(error);
    } finally {
      setActionBusy(false);
    }
  };
  const persistView = (run: () => Promise<Question>, message: string) =>
    void mutate(
      async () => {
        const updated = await run();
        setPersonalView(updated.visualization);
        setSharedView(updated.sharedVisualization);
        notice.success(message);
      },
      () => {},
    );
  return (
    <>
      <div className="dp-section-head">
        <div>
          <h2>{question.name}</h2>
          {question.description && <p>{question.description}</p>}
        </div>
        <button
          disabled={actionBusy || mode !== 'view'}
          aria-label={question.favorite ? '取消收藏' : '收藏查询'}
          aria-pressed={question.favorite}
          onClick={() => void mutate(() => favoriteQuestion(question.id, !question.favorite), onChanged)}
        >
          <Star size={18} fill={question.favorite ? 'currentColor' : 'none'} />
        </button>
      </div>
      <p className="dp-help">
        由 {question.owner} 保存 · 版本 {question.version + 1} · {new Date(question.updatedAt).toLocaleString()}
      </p>
      {mode === 'view' && (
        <QuestionActions
          question={question}
          execution={execution}
          actionBusy={actionBusy}
          onEdit={setMode}
          onDelete={() => void mutate(() => deleteQuestion(question), onDeleted)}
        />
      )}
      {mode === 'view' && <QuestionRequestPanel question={question} execution={execution} disabled={actionBusy} />}
      {mode === 'view' && <StatusMessage error={execution.current?.error} />}
      {mode === 'view' && execution.current?.review && <PlanSummary {...execution.current.review} />}
      {mode === 'view' && (
        <QueryResults
          execution={execution}
          aggregation={question.definition.aggregation}
          metricLabels={question.presentation?.metricLabels}
          metricFormats={question.presentation?.metricFormats}
          title={question.presentation?.title}
          onDrilldown={(group, signal, token) =>
            drilldownQuestion(question, group, execution.current?.parameters, signal, token)
          }
          initialView={personalView ?? sharedView?.config ?? null}
          sharedView={sharedView}
          onSaveView={(view) => persistView(() => saveQuestionVisualization(question.id, view), '已保存为我的默认视图')}
          onShareView={(view) =>
            persistView(() => shareQuestionVisualization(question.id, view), '已设为共享视图，其他用户可采用')
          }
        />
      )}
      {mode === 'edit' && (
        <SavedQueryEditor
          question={{ ...question, visualization: personalView, sharedVisualization: sharedView }}
          onSaved={(saved) => {
            setMode('view');
            if (saved.id === question.id) {
              notice.success('查询已重新校验并保存');
              onChanged();
            } else {
              onCopySaved(saved.id);
            }
          }}
          onClose={() => setMode('view')}
          onReload={onChanged}
        />
      )}
      {mode === 'copy' && (
        <CopyQuestionForm question={question} onClose={() => setMode('view')} onCopied={onCopySaved} />
      )}
      {mode === 'share' && <QuestionSharingForm entry={entry} onSaved={onChanged} onClose={() => setMode('view')} />}
      {mode === 'view' && <QueryConfiguration question={question} />}
      {mode === 'view' && (
        <QuestionExecutionPanel
          question={question}
          parameters={execution.current?.parameters}
          requiresRun={execution.exportRequiresRun}
        />
      )}
    </>
  );
}

function UnavailableQuestion({
  entry,
  onChanged,
  onDeleted,
}: {
  entry: ManagedQuestion;
  onChanged: () => void;
  onDeleted: () => void;
}) {
  const { summary, editable } = entry;
  const [sharing, setSharing] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const remove = async () => {
    setBusy(true);
    setError('');
    try {
      await deleteQuestion(summary);
      onDeleted();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '删除查询失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <h2>{summary.name}</h2>
      <p className="dp-help">
        由 {summary.owner} 保存 · 版本 {summary.version + 1} · {new Date(summary.updatedAt).toLocaleString()}
      </p>
      <p role="status">当前数据集、范围或字段不可用。此查询暂时无法打开配置或运行。</p>
      {editable && (
        <div className="dp-actions">
          {summary.visibility !== 'PRIVATE' && (
            <button disabled={busy || sharing} onClick={() => setSharing(true)}>
              管理共享
            </button>
          )}
          {!sharing && <QuestionDeleteAction name={summary.name} busy={busy} onDelete={() => void remove()} />}
        </div>
      )}
      {sharing && <QuestionSharingForm entry={entry} onSaved={onChanged} onClose={() => setSharing(false)} />}
      <StatusMessage error={error} />
    </>
  );
}
