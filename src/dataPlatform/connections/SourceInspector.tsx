import { useCallback, useRef, useState } from 'react';
import { Play, X } from 'lucide-react';
import { connectionHistory, listObjects, objectFields, previewObject } from '../api';
import type { Connection, DataObject, Filter, ReadResult } from '../types';
import { useRemote } from '../useRemote';
import { InputField, ResultTable, StatusMessage } from '../components/Primitives';
import { FilterEditor } from '../components/FilterEditor';
import { DatasetFromObject } from '../datasets/DatasetFromObject';
import { formatCheckTime } from './connectionStatus';
import { CertificateCheck } from './CertificateCheck';
import { MetadataSyncCheck } from './MetadataSyncCheck';

export function SourceInspector({ source, onClose }: { source: Connection; onClose: () => void }) {
  const load = useCallback(() => listObjects(source.id), [source.id]);
  const objects = useRemote(load);
  const [selected, setSelected] = useState<DataObject | null>(null);
  const [apiPath, setApiPath] = useState('/players');
  const [resultPath, setResultPath] = useState('');
  const http = source.settings.databaseType === 'HTTP_JSON';
  return (
    <section className="dp-editor">
      <div className="dp-section-head">
        <div>
          <span className="dp-eyebrow">EXPLORE & MAP</span>
          <h2>{source.name}</h2>
          <p>发现数据字段，然后建立可复用的业务数据集。</p>
        </div>
        <button aria-label="关闭数据浏览" onClick={onClose}>
          <X size={19} />
        </button>
      </div>
      <StatusMessage busy={objects.busy} error={objects.error} retry={objects.refresh} />
      {http ? (
        <form
          className="dp-form-grid"
          onSubmit={(event) => {
            event.preventDefault();
            setSelected({ name: apiPath, namespace: resultPath, kind: 'API' });
          }}
        >
          <InputField label="读取资源路径">
            <input
              required
              value={apiPath}
              onChange={(event) => setApiPath(event.target.value)}
              placeholder="/players"
            />
          </InputField>
          <InputField label="响应结果路径" hint="响应为数组时留空；嵌套列表可填写 data.rows。">
            <input value={resultPath} onChange={(event) => setResultPath(event.target.value)} />
          </InputField>
          <button type="submit" className="primary">
            发现响应字段
          </button>
        </form>
      ) : (
        <InputField label="选择数据对象">
          <select
            value={selected ? `${selected.namespace}/${selected.name}` : ''}
            onChange={(event) =>
              setSelected(
                objects.value?.find((item) => `${item.namespace}/${item.name}` === event.target.value) || null,
              )
            }
          >
            <option value="">请选择表、集合或索引</option>
            {objects.value?.map((item) => (
              <option key={`${item.namespace}/${item.name}`} value={`${item.namespace}/${item.name}`}>
                {item.namespace ? `${item.namespace} / ` : ''}
                {item.name}
              </option>
            ))}
          </select>
        </InputField>
      )}
      {selected && <ObjectPreview key={`${selected.namespace}/${selected.name}`} source={source} object={selected} />}
      <HealthHistory id={source.id} />
      <MetadataSyncCheck source={source} />
      <CertificateCheck source={source} />
    </section>
  );
}

function ObjectPreview({ source, object }: { source: Connection; object: DataObject }) {
  const load = useCallback(
    () => objectFields(source.id, object.name, object.namespace),
    [source.id, object.name, object.namespace],
  );
  const metadata = useRemote(load);
  const [selected, setSelected] = useState<string[] | null>(null);
  const [filters, setFilters] = useState<Filter[]>([]);
  const [result, setResult] = useState<ReadResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [create, setCreate] = useState(false);
  const [filterFields, setFilterFields] = useState<string[]>([]);
  const requestId = useRef(0);
  const resultFields = metadata.value?.filter((field) => !field.filterOnly) ?? [];
  const fields = selected ?? resultFields.slice(0, 8).map((field) => field.name);
  const nestedFields = metadata.value?.filter((field) => field.filterOnly && field.type !== 'UNKNOWN') ?? [];
  const run = async () => {
    const currentRequest = ++requestId.current;
    setBusy(true);
    setError('');
    setResult(null);
    try {
      const next = await previewObject(source.id, {
        namespace: object.namespace,
        object: object.name,
        fields,
        filters,
        sort: [],
        limit: 20,
      });
      if (currentRequest === requestId.current) setResult(next);
    } catch (error) {
      if (currentRequest === requestId.current) setError(error instanceof Error ? error.message : '读取失败');
    } finally {
      if (currentRequest === requestId.current) setBusy(false);
    }
  };
  return (
    <div className="dp-object-preview">
      <StatusMessage busy={metadata.busy} error={metadata.error} retry={metadata.refresh} />
      {!!metadata.value?.length && (
        <>
          <div className="dp-field-chips" role="group" aria-label="选择预览字段">
            {resultFields.map((field) => (
              <label key={field.name}>
                <input
                  type="checkbox"
                  checked={fields.includes(field.name)}
                  onChange={(event) => {
                    requestId.current += 1;
                    setBusy(false);
                    setSelected(
                      event.target.checked ? [...fields, field.name] : fields.filter((name) => name !== field.name),
                    );
                    setResult(null);
                  }}
                />
                <span>
                  {field.name}
                  <small>{field.type}</small>
                </span>
              </label>
            ))}
          </div>
          {source.settings.databaseType !== 'HTTP_JSON' && (
            <FilterEditor
              allowRelativeTime
              fields={metadata.value}
              value={filters}
              onChange={(value) => {
                requestId.current += 1;
                setBusy(false);
                setFilters(value);
                setResult(null);
              }}
            />
          )}
          <div className="dp-actions">
            <button className="primary" disabled={busy || !fields.length} onClick={() => void run()}>
              <Play size={15} />
              {busy ? '读取中…' : '预览 20 行'}
            </button>
            <button onClick={() => setCreate(!create)}>映射为业务数据集</button>
          </div>
          <StatusMessage error={error} />
          {result && <ResultTable result={result} />}
          {create && nestedFields.length > 0 && (
            <fieldset className="dp-filter-editor">
              <legend>登记嵌套筛选字段</legend>
              <div className="dp-field-chips">
                {nestedFields.map((field) => (
                  <label key={field.name}>
                    <input
                      type="checkbox"
                      checked={filterFields.includes(field.name)}
                      onChange={(event) =>
                        setFilterFields(
                          event.target.checked
                            ? [...filterFields, field.name]
                            : filterFields.filter((name) => name !== field.name),
                        )
                      }
                    />
                    {field.name}
                  </label>
                ))}
              </div>
            </fieldset>
          )}
          {create && (
            <DatasetFromObject
              source={source}
              object={object}
              fields={metadata.value.filter(
                (field) => fields.includes(field.name) || filterFields.includes(field.name),
              )}
              allFields={metadata.value}
            />
          )}
        </>
      )}
      {metadata.value?.length === 0 && (
        <p className="dp-help">没有发现字段。MongoDB 和 API 需要至少一条样例记录；请确认读取权限和数据对象。</p>
      )}
    </div>
  );
}

function HealthHistory({ id }: { id: number }) {
  const load = useCallback(() => connectionHistory(id), [id]);
  const remote = useRemote(load);
  return (
    <details className="dp-history">
      <summary>最近连接检查（最多保留 50 条，展示最新 20 条）</summary>
      <StatusMessage error={remote.error} />
      {remote.value?.map((check) => (
        <div key={check.id}>
          <span
            className={`dp-badge ${check.success ? (check.verification === 'ENDPOINT' ? 'success' : '') : 'danger'}`}
          >
            {check.success ? (check.verification === 'CONFIGURATION_ONLY' ? '仅配置检查' : '通过') : '失败'}
          </span>
          <time>{formatCheckTime(check.checkedAt)}</time>
          <span className="dp-check-version" title="该检查结果对应的连接配置版本">
            配置 v{check.configVersion}
          </span>
          <span>{check.latencyMs} ms</span>
          <small>{check.message}</small>
        </div>
      ))}
      {remote.value?.length === 0 && <p className="dp-help">尚无检查记录。</p>}
    </details>
  );
}
