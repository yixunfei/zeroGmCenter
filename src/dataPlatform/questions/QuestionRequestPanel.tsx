import { useCallback, useState } from 'react';
import { Play } from 'lucide-react';
import { readableDatasetMetadata } from '../api';
import { FilterValue, operators } from '../components/FilterEditor';
import { StatusMessage } from '../components/Primitives';
import { useRemote } from '../useRemote';
import { openQuestionSession, runQuestionWithParameters } from './api';
import { parameterFilters } from './questionParameters';
import type { Question } from './types';
import type { useQueryRun } from './useQueryRun';

type Props = { question: Question; execution: ReturnType<typeof useQueryRun>; disabled: boolean };

export function QuestionRequestPanel(props: Props) {
  const [started, setStarted] = useState(false);
  if (!props.question.presentation?.runParameters.length) return null;
  return (
    <details className="dp-field-catalog" onToggle={(event) => event.currentTarget.open && setStarted(true)}>
      <summary>填写运行参数</summary>
      {started && <ParameterRequest {...props} />}
    </details>
  );
}

function ParameterRequest({ question, execution, disabled }: Props) {
  const context = question.definition.context;
  const remote = useRemote(
    useCallback(() => readableDatasetMetadata(question.datasetId, context), [question.datasetId, context]),
  );
  const [draft, setDraft] = useState<Record<string, unknown>>({});
  const released = new Set(question.presentation?.runParameters ?? []);
  const items = parameterFilters(question.definition).flatMap((filter) => {
    if (!released.has(filter.field)) return [];
    const field = remote.value?.fields.find((candidate) => candidate.name === filter.field && candidate.filterable);
    return field ? [{ filter, field }] : [];
  });
  const isEdited = (name: string) => Object.prototype.hasOwnProperty.call(draft, name);
  const submit = (continuous: boolean) => {
    const parameters = Object.fromEntries(
      items.filter(({ field }) => isEdited(field.name)).map(({ field }) => [field.name, draft[field.name]]),
    );
    void execution.run(
      async (signal) =>
        continuous
          ? { page: await openQuestionSession(question, parameters) }
          : { result: await runQuestionWithParameters(question, parameters, signal) },
      { parameters },
    );
  };
  return (
    <>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {remote.value && items.length === 0 && <p className="dp-help">当前范围没有可填写的运行参数。</p>}
      {items.length > 0 && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            submit(false);
          }}
        >
          <fieldset className="dq-edit-lock" disabled={disabled || execution.busy}>
            <p className="dp-help">预览、连续读取和选用本次参数的导出会使用填写值。</p>
            <div className="dp-scope-grid">
              {items.map(({ filter, field }) => {
                const name = field.label || field.name;
                return (
                  <div className="dp-field" key={field.name}>
                    <span>
                      {name} · {operators.find(([operator]) => operator === filter.operator)?.[1] ?? filter.operator}
                    </span>
                    <FilterValue
                      field={field}
                      label={`运行参数 ${name}`}
                      value={isEdited(field.name) ? draft[field.name] : filter.value}
                      onChange={(value) => setDraft((current) => ({ ...current, [field.name]: value }))}
                    />
                  </div>
                );
              })}
            </div>
            <div className="dp-actions">
              <button type="submit" className="primary">
                <Play size={16} />
                使用参数运行
              </button>
              <button type="button" onClick={() => submit(true)}>
                使用参数连续读取
              </button>
              <button type="button" disabled={!Object.keys(draft).length} onClick={() => setDraft({})}>
                恢复保存值
              </button>
            </div>
          </fieldset>
        </form>
      )}
    </>
  );
}
