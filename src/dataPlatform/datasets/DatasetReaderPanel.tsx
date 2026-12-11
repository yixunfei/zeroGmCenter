import { Fragment, useCallback, useState } from 'react';
import { useScope } from '../../scope';
import { readableDatasets, scopeOptions } from '../api';
import { emptyContext, type Context } from '../types';
import { useRemote } from '../useRemote';
import { EmptyState, InputField, StatusMessage } from '../components/Primitives';
import { ContextSelector } from '../routing/ScopeControls';
import { AdHocQueryEditor } from '../questions/AdHocQueryEditor';
import { DatasetMetadataPanel } from './DatasetMetadataPanel';

export function DatasetReaderPanel() {
  const { gameId, environmentId } = useScope();
  if (!gameId) return <EmptyState title="选择要查询的游戏">在顶部选择项目。只会显示已向你授权的数据集。</EmptyState>;
  return <ScopedReader key={`${gameId}:${environmentId}`} gameId={gameId} environmentId={environmentId} />;
}

function ScopedReader({ gameId, environmentId }: { gameId: number; environmentId?: number }) {
  const options = useRemote(useCallback(() => scopeOptions(gameId), [gameId]));
  const [context, setContext] = useState<Context>({ ...emptyContext(), environmentId: environmentId || null });
  const catalog = useRemote(useCallback(() => readableDatasets(gameId, context), [gameId, context]));
  const [selected, setSelected] = useState<number>();
  const dataset = catalog.value?.find((item) => item.id === selected) || catalog.value?.[0];
  return (
    <div className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>业务数据查询</h2>
          <p>选择业务范围与数据，字段和来源由管理员统一维护。</p>
        </div>
      </div>
      <StatusMessage busy={options.busy} error={options.error} retry={options.refresh} />
      {options.value && <ContextSelector value={context} options={options.value} onChange={setContext} />}
      <StatusMessage busy={catalog.busy} error={catalog.error} retry={catalog.refresh} />
      {catalog.value?.length === 0 && (
        <EmptyState title="所选范围没有可用数据集">调整地区、渠道或区服，或请管理员授权相应数据范围。</EmptyState>
      )}
      {!!catalog.value?.length && (
        <InputField label="选择业务数据集">
          <select value={dataset?.id || ''} onChange={(event) => setSelected(Number(event.target.value))}>
            {catalog.value.map((item) => (
              <option key={item.id} value={item.id}>
                {item.name}
              </option>
            ))}
          </select>
        </InputField>
      )}
      {dataset && (
        <Fragment key={`${dataset.id}:${JSON.stringify(context)}`}>
          <DatasetMetadataPanel datasetId={dataset.id} context={context} />
          <AdHocQueryEditor dataset={dataset} context={context} />
        </Fragment>
      )}
    </div>
  );
}
