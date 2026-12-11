import { useCallback, useState } from 'react';
import { drilldownDataset, previewDataset, readableDatasets, scopeOptions } from '../api';
import { useRemote } from '../useRemote';
import { EmptyState, StatusMessage } from '../components/Primitives';
import { ContextSelector } from '../routing/ScopeControls';
import { QueryFieldsEditor } from './QueryFieldsEditor';
import { QuestionSavePanel } from './QuestionSavePanel';
import { QueryResults } from './QueryResults';
import { useQueryRun } from './useQueryRun';
import type { Question } from './types';

export function SavedQueryEditor({
  question,
  onSaved,
  onClose,
  onReload,
}: {
  question: Question;
  onSaved: (question: Question) => void;
  onClose: () => void;
  onReload: () => void;
}) {
  const [definition, setDefinition] = useState(question.definition);
  const [busy, setBusy] = useState(false);
  const { context } = definition;
  const options = useRemote(useCallback(() => scopeOptions(question.gameId), [question.gameId]));
  const datasets = useRemote(
    useCallback(
      async () => ({ context, items: await readableDatasets(question.gameId, context) }),
      [question.gameId, context],
    ),
  );
  const currentDatasets = datasets.value?.context === context ? datasets.value.items : undefined;
  const dataset = currentDatasets?.find((item) => item.id === question.datasetId);
  const preview = useQueryRun(JSON.stringify([question.datasetId, definition]));
  return (
    <fieldset className="dq-saved-editor dq-edit-lock" disabled={busy}>
      <button type="button" onClick={onClose}>
        取消编辑
      </button>
      <StatusMessage
        busy={options.busy || datasets.busy}
        error={options.error || datasets.error}
        retry={() => {
          options.refresh();
          datasets.refresh();
        }}
      />
      {options.value && (
        <ContextSelector
          options={options.value}
          value={definition.context}
          onChange={(context) => setDefinition({ ...definition, context })}
        />
      )}
      {dataset ? (
        <>
          <QueryFieldsEditor
            datasetId={dataset.id}
            fields={dataset.fields}
            value={definition}
            onChange={setDefinition}
          />
          <button
            type="button"
            disabled={preview.busy || !definition.fields.length}
            onClick={() =>
              void preview.run(async (signal) => ({
                result: await previewDataset(dataset.id, definition, false, signal),
              }))
            }
          >
            预览当前草稿
          </button>
          <StatusMessage error={preview.current?.error} />
          <QueryResults
            execution={preview}
            aggregation={definition.aggregation}
            onDrilldown={(group, signal, token) => drilldownDataset(dataset.id, definition, group, signal, token)}
          />
        </>
      ) : (
        currentDatasets && <EmptyState title="此范围内无法读取原数据集">请选择有权限的范围，或联系管理员。</EmptyState>
      )}
      <QuestionSavePanel
        gameId={question.gameId}
        datasetId={question.datasetId}
        definition={definition}
        datasetAvailable={!!dataset}
        editing={question}
        source={question}
        onBusyChange={setBusy}
        onSaved={onSaved}
        onClose={onClose}
        onReload={onReload}
      />
    </fieldset>
  );
}
