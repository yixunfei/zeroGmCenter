import { useCallback, useState } from 'react';
import { readableDatasetMetadata } from '../api';
import { StatusMessage } from '../components/Primitives';
import type { Context } from '../types';
import { useRemote } from '../useRemote';

export function DatasetMetadataPanel({ datasetId, context }: { datasetId: number; context: Context }) {
  const [started, setStarted] = useState(false);
  return (
    <details className="dp-field-catalog" onToggle={(event) => event.currentTarget.open && setStarted(true)}>
      <summary>数据集元信息</summary>
      {started && <FieldCatalog datasetId={datasetId} context={context} />}
    </details>
  );
}

function FieldCatalog({ datasetId, context }: { datasetId: number; context: Context }) {
  const remote = useRemote(useCallback(() => readableDatasetMetadata(datasetId, context), [datasetId, context]));
  const data = remote.value;
  return (
    <>
      <StatusMessage busy={remote.busy} error={remote.error} retry={remote.refresh} />
      {data && (
        <>
          {data.description && <p className="dp-help dp-field-description">{data.description}</p>}
          <p className="dp-help">{data.sourceType ? `来源 ${data.sourceType}` : '当前范围暂无可用数据来源'}</p>
          <div className="dp-table-scroll">
            <table aria-label="授权字段元信息">
              <thead>
                <tr>
                  <th>字段</th>
                  <th>类型</th>
                  <th>用途说明</th>
                  <th>可用操作</th>
                </tr>
              </thead>
              <tbody>
                {data.fields.map((field) => {
                  const actions = [
                    field.selectable && (field.masked ? '查看脱敏值' : '查看'),
                    field.filterable && '筛选',
                    field.sortable && '排序',
                    field.groupable && '分组',
                    field.exportable && '作为导出字段',
                  ].filter(Boolean);
                  return (
                    <tr key={field.name}>
                      <td>
                        {field.label || field.name}
                        {field.label && <small>{field.name}</small>}
                      </td>
                      <td>
                        {field.nativeType ?? field.type}
                        {field.nullable ? ' · 可空' : ''}
                      </td>
                      <td className="dp-field-description">{field.description || '—'}</td>
                      <td>{actions.join(' · ') || '—'}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </>
      )}
    </>
  );
}
