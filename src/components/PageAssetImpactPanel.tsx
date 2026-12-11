import { useCallback, useState } from 'react';
import { getPageAssetImpact, type PageAssetPlacement } from '../pageAssetApi';
import { useRemote } from '../dataPlatform/useRemote';
import { StatusMessage } from '../dataPlatform/components/Primitives';

function Placement({ data }: { data?: PageAssetPlacement }) {
  if (!data) return '—';
  return (
    <>
      <div>{data.name}</div>
      <small>{data.route}</small>
      <div>{data.references.map(({ revision, count }) => `版本 ${revision} × ${count}`).join('，')}</div>
    </>
  );
}

export function PageAssetImpactPanel({ assetId }: { assetId: number }) {
  const [cursors, setCursors] = useState([0]);
  const cursor = cursors[cursors.length - 1];
  const impact = useRemote(
    useCallback(async () => ({ cursor, result: await getPageAssetImpact(assetId, cursor) }), [assetId, cursor]),
  );
  const current = impact.value?.cursor === cursor ? impact.value?.result : undefined;
  const next = current?.nextAfterPageId;
  return (
    <section aria-label="模板影响范围" className="nested-editor">
      <StatusMessage busy={impact.busy} error={impact.error} retry={impact.refresh} />
      {current && !current.items.length && (
        <p>{next == null && cursor === 0 ? '暂无保存的页面引用此模板。' : '本批页面没有模板引用。'}</p>
      )}
      {!!current?.items.length && (
        <table aria-label="页面模板引用">
          <thead>
            <tr>
              <th>页面</th>
              <th>草稿引用</th>
              <th>已发布引用</th>
            </tr>
          </thead>
          <tbody>
            {current.items.map(({ pageId, enabled, draft, published }) => (
              <tr key={pageId}>
                <td>
                  #{pageId}
                  {!enabled && ' · 已停用'}
                </td>
                <td>
                  <Placement data={draft} />
                </td>
                <td>
                  <Placement data={published} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {(cursors.length > 1 || next != null) && (
        <div className="toolbar">
          <button
            type="button"
            className="outline"
            disabled={impact.busy || cursors.length === 1}
            onClick={() => setCursors((current) => current.slice(0, -1))}
          >
            上一批页面
          </button>
          <button
            type="button"
            className="outline"
            disabled={impact.busy || next == null}
            onClick={() => next != null && setCursors((current) => [...current, next])}
          >
            下一批页面
          </button>
        </div>
      )}
    </section>
  );
}
