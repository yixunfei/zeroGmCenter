import { useState } from 'react';
import { Link } from 'react-router-dom';
import { Play, RefreshCw, Save, ScanLine } from 'lucide-react';
import { hasPermission, useAuth } from '../../auth';
import { drilldownDataset, previewDataset } from '../api';
import type { Context, Dataset, PreviewRequest } from '../types';
import { StatusMessage } from '../components/Primitives';
import { QueryResults } from './QueryResults';
import { QueryFieldsEditor } from './QueryFieldsEditor';
import { previewPlan, openDatasetSession } from './api';
import { PlanSummary } from './PlanSummary';
import { QuestionSavePanel } from './QuestionSavePanel';
import { useQueryRun } from './useQueryRun';
import type { Question } from './types';

export function AdHocQueryEditor({ dataset, context }: { dataset: Dataset; context: Context }) {
  const { user } = useAuth();
  const [definition, setDefinition] = useState<PreviewRequest>({
    context,
    fields: dataset.fields.filter((field) => !field.filterOnly).map((field) => field.name),
    filters: [],
    sort: [],
    limit: 20,
  });
  const [saving, setSaving] = useState(false);
  const [saved, setSaved] = useState<Pick<Question, 'id' | 'name'>>();
  const [saveBusy, setSaveBusy] = useState(false);
  const execution = useQueryRun(JSON.stringify([dataset.id, definition]));
  const canSave = !!user && hasPermission(user, 'query:manage');
  return (
    <fieldset className="dq-edit-lock" disabled={saveBusy}>
      <QueryFieldsEditor
        datasetId={dataset.id}
        fields={dataset.fields}
        value={definition}
        onChange={(value) => {
          setDefinition(value);
          setSaved(undefined);
        }}
      />
      <div className="dp-actions">
        <button
          disabled={execution.busy || !definition.fields.length}
          onClick={() =>
            void execution.run(async () => ({
              review: { plan: await previewPlan(dataset.id, definition), requiresReview: false },
            }))
          }
        >
          <ScanLine size={16} />
          查看执行范围
        </button>
        <button
          className="primary"
          disabled={execution.busy || !definition.fields.length}
          onClick={() =>
            void execution.run(async (signal) => ({
              result: await previewDataset(dataset.id, definition, false, signal),
            }))
          }
        >
          <Play size={16} />
          {execution.busy ? '执行中…' : '运行查询'}
        </button>
        {execution.current?.result && !definition.aggregation && (
          <button
            disabled={execution.busy}
            onClick={() =>
              void execution.run(async (signal) => ({
                result: await previewDataset(dataset.id, definition, true, signal),
              }))
            }
          >
            <RefreshCw size={16} />
            刷新源数据
          </button>
        )}
        <button
          disabled={execution.busy || !definition.fields.length}
          onClick={() => void execution.run(async () => ({ page: await openDatasetSession(dataset.id, definition) }))}
        >
          连续读取
        </button>
        {canSave && (
          <button disabled={execution.busy || !definition.fields.length || saving} onClick={() => setSaving(true)}>
            <Save size={16} />
            保存查询
          </button>
        )}
      </div>
      <StatusMessage error={execution.current?.error} />
      {execution.current?.review && <PlanSummary plan={execution.current.review.plan} />}
      <QueryResults
        execution={execution}
        aggregation={definition.aggregation}
        onDrilldown={(group, signal, token) => drilldownDataset(dataset.id, definition, group, signal, token)}
      />
      {saved && (
        <p className="dp-success" role="status">
          已保存「{saved.name}」 <Link to={`/queries?question=${saved.id}`}>打开已保存查询</Link>
        </p>
      )}
      {saving && (
        <QuestionSavePanel
          gameId={dataset.gameId}
          datasetId={dataset.id}
          definition={definition}
          onBusyChange={setSaveBusy}
          onClose={() => setSaving(false)}
          onSaved={(question) => {
            setSaving(false);
            setSaved({ id: question.id, name: question.name });
          }}
        />
      )}
    </fieldset>
  );
}
