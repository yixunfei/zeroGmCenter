import { Copy, Pencil, Play, ScanLine, Share2 } from 'lucide-react';
import { hasPermission, useAuth } from '../../auth';
import { questionPlan, runQuestion, openQuestionSession } from './api';
import type { useQueryRun } from './useQueryRun';
import type { Question } from './types';
import { QuestionDeleteAction } from './QuestionDeleteAction';

export function QuestionActions({
  question,
  execution,
  actionBusy,
  onEdit,
  onDelete,
}: {
  question: Question;
  execution: ReturnType<typeof useQueryRun>;
  actionBusy: boolean;
  onEdit: (mode: 'edit' | 'copy' | 'share') => void;
  onDelete: () => void;
}) {
  const { user } = useAuth();
  return (
    <div className="dp-actions">
      <button
        className="primary"
        disabled={execution.busy || actionBusy}
        onClick={() => void execution.run(async (signal) => ({ result: await runQuestion(question, signal) }))}
      >
        <Play size={16} />
        运行保存的查询
      </button>
      <button
        disabled={execution.busy || actionBusy}
        onClick={() => void execution.run(async () => ({ page: await openQuestionSession(question) }))}
      >
        连续读取
      </button>
      <button
        disabled={execution.busy || actionBusy}
        onClick={() => void execution.run(async () => ({ review: await questionPlan(question.id) }))}
      >
        <ScanLine size={16} />
        查看执行范围
      </button>
      {question.editable && (
        <button disabled={actionBusy} onClick={() => onEdit('edit')}>
          <Pencil size={16} />
          编辑查询
        </button>
      )}
      {question.editable && (
        <button disabled={actionBusy} onClick={() => onEdit('share')}>
          <Share2 size={16} />
          管理共享
        </button>
      )}
      {user && hasPermission(user, 'query:manage') && (
        <button disabled={actionBusy} onClick={() => onEdit('copy')}>
          <Copy size={16} />
          另存副本
        </button>
      )}
      {question.editable && <QuestionDeleteAction name={question.name} busy={actionBusy} onDelete={onDelete} />}
    </div>
  );
}
