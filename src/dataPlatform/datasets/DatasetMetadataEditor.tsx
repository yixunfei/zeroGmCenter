import { useCallback, useState } from 'react';
import type { ApiError } from '../../apiClient';
import { editableDatasetMetadata, saveDatasetMetadata } from '../api';
import { InputField, StatusMessage } from '../components/Primitives';
import type { Dataset, DatasetFieldNote, EditableDatasetMetadata } from '../types';
import { useRemote } from '../useRemote';

export function DatasetMetadataEditor({ dataset }: { dataset: Dataset }) {
  const [started, setStarted] = useState(false);
  return (
    <details className="dp-field-catalog" onToggle={(event) => event.currentTarget.open && setStarted(true)}>
      <summary>编辑数据集元信息</summary>
      {started && <MetadataEditor dataset={dataset} />}
    </details>
  );
}

function MetadataEditor({ dataset }: { dataset: Dataset }) {
  const remote = useRemote(useCallback(() => editableDatasetMetadata(dataset.id), [dataset.id]));
  return (
    <>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {remote.value && <DocumentationForm dataset={dataset} initial={remote.value} onReload={remote.refresh} />}
    </>
  );
}

function DocumentationForm({
  dataset,
  initial,
  onReload,
}: {
  dataset: Dataset;
  initial: EditableDatasetMetadata;
  onReload: () => void;
}) {
  const [draft, setDraft] = useState(initial);
  const [busy, setBusy] = useState(false);
  const [saved, setSaved] = useState(false);
  const [failure, setFailure] = useState<ApiError>();
  const conflict = failure?.status === 409;
  const updateField = (name: string, patch: DatasetFieldNote) => {
    setSaved(false);
    setDraft((state) => ({
      ...state,
      documentation: {
        ...state.documentation,
        fields: {
          ...state.documentation.fields,
          [name]: { ...state.documentation.fields[name], ...patch },
        },
      },
    }));
  };
  const save = async () => {
    if (busy || conflict) return;
    setBusy(true);
    setFailure(undefined);
    setSaved(false);
    try {
      setDraft(await saveDatasetMetadata(dataset.id, draft));
      setSaved(true);
    } catch (error) {
      setFailure(error instanceof Error ? error : new Error('保存元信息失败'));
    } finally {
      setBusy(false);
    }
  };
  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        void save();
      }}
    >
      <fieldset className="dq-edit-lock" disabled={busy}>
        <InputField label="数据集说明">
          <textarea
            rows={2}
            maxLength={700}
            value={draft.documentation.description ?? ''}
            onChange={(event) => {
              const description = event.target.value;
              setSaved(false);
              setDraft((state) => ({ ...state, documentation: { ...state.documentation, description } }));
            }}
          />
        </InputField>
        {dataset.fields.map((field) => (
          <fieldset className="dp-filter-editor" key={field.name}>
            <legend>
              {field.name} · {field.type}
            </legend>
            <div className="dp-scope-grid">
              <InputField label={`显示名 ${field.name}`}>
                <input
                  maxLength={80}
                  value={draft.documentation.fields[field.name]?.label ?? ''}
                  onChange={(event) => updateField(field.name, { label: event.target.value })}
                />
              </InputField>
              <InputField label={`用途说明 ${field.name}`}>
                <textarea
                  rows={2}
                  maxLength={300}
                  value={draft.documentation.fields[field.name]?.description ?? ''}
                  onChange={(event) => updateField(field.name, { description: event.target.value })}
                />
              </InputField>
            </div>
          </fieldset>
        ))}
        <StatusMessage error={failure?.message} />
        <div className="dp-actions">
          <button className="primary" type="submit" disabled={conflict}>
            {busy ? '保存中…' : '保存元信息'}
          </button>
          <small>元信息版本 {draft.version}</small>
          {conflict && (
            <button type="button" onClick={onReload}>
              放弃草稿并加载最新版本
            </button>
          )}
          {saved && <span role="status">已保存元信息</span>}
        </div>
      </fieldset>
    </form>
  );
}
