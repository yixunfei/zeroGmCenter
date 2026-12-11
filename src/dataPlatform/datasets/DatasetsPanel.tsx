import { useCallback, useState } from 'react';
import { Layers } from 'lucide-react';
import { useScope } from '../../scope';
import { deleteDataset, listBindings, listConnections, listDatasets, listRoutes, scopeOptions } from '../api';
import { useNotice } from '../../notifications';
import type { ConnectorType, Dataset, ScopeOptions } from '../types';
import { useRemote } from '../useRemote';
import { EmptyState, StatusMessage } from '../components/Primitives';
import { DimensionManager } from '../routing/DimensionManager';
import { RoutesPanel } from '../routing/RoutesPanel';
import { GrantsPanel } from '../routing/GrantsPanel';
import { BindingList } from './BindingList';
import { DatasetMetadataEditor } from './DatasetMetadataEditor';

export function DatasetsPanel() {
  const { gameId } = useScope();
  if (!gameId)
    return (
      <EmptyState title="选择一个游戏项目">
        在顶部选择项目，管理它的业务数据集与路由。不使用地区、渠道或区服时可直接配置默认来源。
      </EmptyState>
    );
  return <GameDatasets key={gameId} gameId={gameId} />;
}

function GameDatasets({ gameId }: { gameId: number }) {
  const remote = useRemote(
    useCallback(
      async () => ({
        datasets: await listDatasets(gameId),
        options: await scopeOptions(gameId),
        connectionTypes: await connectionTypeIndex(),
      }),
      [gameId],
    ),
  );
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const selected = remote.value?.datasets.find((item) => item.id === selectedId) || remote.value?.datasets[0];
  return (
    <div className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>数据集与路由</h2>
          <p>业务数据保持统一，实际来源按项目部署配置。</p>
        </div>
        <button onClick={remote.refresh}>刷新目录</button>
      </div>
      <DimensionManager gameId={gameId} onSaved={remote.refresh} />
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {remote.value && !remote.value.datasets.length && (
        <EmptyState title="还没有业务数据集">在“数据连接”中浏览一个表、集合或 API，选择字段后创建数据集。</EmptyState>
      )}
      {!!remote.value?.datasets.length && (
        <div className="dp-dataset-layout">
          <aside className="dp-dataset-list" aria-label="数据集目录">
            {remote.value.datasets.map((item) => (
              <button
                key={item.id}
                className={selected?.id === item.id ? 'selected' : ''}
                onClick={() => setSelectedId(item.id)}
              >
                <Layers size={17} />
                <span>
                  <b>{item.name}</b>
                  <small>
                    {item.fields.length} 字段 · {item.key}
                  </small>
                </span>
              </button>
            ))}
          </aside>
          {selected && (
            <DatasetDetail
              key={selected.id}
              dataset={selected}
              options={remote.value.options}
              connectionTypes={remote.value.connectionTypes}
              onDeleted={remote.refresh}
            />
          )}
        </div>
      )}
    </div>
  );
}

/** Connector types keyed by connection id, so the binding list never guesses from names or paths. */
async function connectionTypeIndex(): Promise<Record<number, ConnectorType>> {
  const connections = await listConnections();
  return Object.fromEntries(connections.map((item) => [item.id, item.settings.databaseType]));
}

function DatasetDetail({
  dataset,
  options,
  connectionTypes,
  onDeleted,
}: {
  dataset: Dataset;
  options: ScopeOptions;
  connectionTypes: Record<number, ConnectorType>;
  onDeleted: () => void;
}) {
  const notice = useNotice();
  const remove = async () => {
    if (!window.confirm(`删除数据集「${dataset.name}」？请先移除它的路由、映射与授权。原始数据不会被删除。`)) return;
    try {
      await deleteDataset(dataset);
      onDeleted();
      notice.success('空数据集已删除');
    } catch (error) {
      notice.error(error);
    }
  };
  const remote = useRemote(
    useCallback(
      async () => ({ bindings: await listBindings(dataset.id), routes: await listRoutes(dataset.id) }),
      [dataset.id],
    ),
  );
  return (
    <div className="dp-dataset-detail">
      <div className="dp-section-head">
        <div>
          <h2>{dataset.name}</h2>
          <p>{dataset.fields.map((field) => field.name).join(' · ')}</p>
        </div>
        <button onClick={() => void remove()} disabled={!remote.value || !!remote.value.bindings.length}>
          删除空数据集
        </button>
      </div>
      <DatasetMetadataEditor dataset={dataset} />
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {remote.value && (
        <>
          <BindingList
            bindings={remote.value.bindings}
            routes={remote.value.routes}
            connectionTypes={connectionTypes}
            refresh={remote.refresh}
          />
          <RoutesPanel
            dataset={dataset}
            bindings={remote.value.bindings}
            routes={remote.value.routes}
            options={options}
            refresh={remote.refresh}
          />
          <GrantsPanel dataset={dataset} options={options} />
        </>
      )}
    </div>
  );
}
