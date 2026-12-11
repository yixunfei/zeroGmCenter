import { useCallback, useState } from 'react';
import { Save, X } from 'lucide-react';
import type { ApiError } from '../../apiClient';
import { useRemote } from '../useRemote';
import { StatusMessage } from '../components/Primitives';
import type { PreviewRequest } from '../types';
import { questionTeams, saveQuestion } from './api';
import type { Question } from './types';
import { QuestionMetadataFields, type QuestionMetadata } from './QuestionMetadataFields';
import { useWriteRequestKey } from './useWriteRequestKey';
import {
  buildPresentation,
  defaultVisualization,
  presentationDraft,
  QuestionPresentationFields,
} from './QuestionPresentationFields';

export function QuestionSavePanel({
  gameId,
  datasetId,
  definition,
  datasetAvailable = true,
  editing,
  source,
  onSaved,
  onClose,
  onReload,
  onBusyChange,
}: {
  gameId: number;
  datasetId: number;
  definition: PreviewRequest;
  datasetAvailable?: boolean;
  editing?: Question;
  source?: Question;
  onSaved: (question: Question) => void;
  onClose: () => void;
  onReload?: () => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const [metadata, setMetadata] = useState<QuestionMetadata>({
    name: editing?.name || '',
    description: editing?.description || '',
    visibility: editing?.visibility || 'PRIVATE',
    teamId: editing?.teamId || null,
  });
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const [versionConflict, setVersionConflict] = useState(false);
  const [copyDraft, setCopyDraft] = useState(false);
  const [presentation, setPresentation] = useState(() => presentationDraft(source ?? editing));
  const updating = copyDraft ? undefined : editing;
  const inheritedView = updating ? undefined : (source?.visualization ?? source?.sharedVisualization?.config);
  const teams = useRemote(useCallback(() => questionTeams(gameId), [gameId]));
  const { keyOf } = useWriteRequestKey();
  const save = async () => {
    if (!datasetAvailable || busy || versionConflict) return;
    setBusy(true);
    onBusyChange?.(true);
    setError('');
    try {
      const body = {
        ...metadata,
        datasetId,
        definition,
        presentation: buildPresentation(definition, presentation),
        defaultView: defaultVisualization(definition.aggregation, presentation.defaultView ?? inheritedView),
        teamId: metadata.visibility === 'TEAM' ? metadata.teamId : null,
        version: updating?.version ?? 0,
      };
      const saved = await saveQuestion(body, updating?.id, keyOf([updating?.id, body]));
      onSaved(saved);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '保存失败');
      if (updating && (failure as ApiError | null)?.code === 'QUESTION_VERSION_CONFLICT') setVersionConflict(true);
    } finally {
      setBusy(false);
      onBusyChange?.(false);
    }
  };
  return (
    <form
      className="dq-save-panel"
      onSubmit={(event) => {
        event.preventDefault();
        void save();
      }}
    >
      <fieldset className="dq-edit-lock" disabled={busy}>
        <div className="dp-section-head">
          <h3>{updating ? '更新保存的查询' : '保存为可复用查询'}</h3>
          <button type="button" aria-label="关闭保存查询" onClick={onClose}>
            <X size={17} />
          </button>
        </div>
        <QuestionMetadataFields value={metadata} onChange={setMetadata} teams={teams.value || []} />
        <QuestionPresentationFields definition={definition} draft={presentation} onChange={setPresentation} />
        <p className="dp-help">共享查询不会授予数据权限。保存时校验并固定当前数据来源配置；不保存查询结果。</p>
        {metadata.visibility === 'TEAM' && (
          <StatusMessage busy={teams.busy} error={teams.error} retry={teams.refresh} />
        )}
        <StatusMessage error={error} />
        {versionConflict && (
          <div className="dp-actions">
            {onReload && (
              <button type="button" onClick={onReload}>
                放弃草稿并加载最新版本
              </button>
            )}
            <button
              type="button"
              onClick={() => {
                setMetadata((draft) => ({ ...draft, visibility: 'PRIVATE', teamId: null }));
                setCopyDraft(true);
                setVersionConflict(false);
                setError('');
              }}
            >
              改为另存草稿
            </button>
          </div>
        )}
        <button
          className="primary"
          type="submit"
          disabled={
            !datasetAvailable ||
            versionConflict ||
            !metadata.name.trim() ||
            !definition.fields.length ||
            (metadata.visibility === 'TEAM' && !metadata.teamId)
          }
        >
          <Save size={15} />
          {busy ? '正在校验…' : '校验并保存查询'}
        </button>
      </fieldset>
    </form>
  );
}
