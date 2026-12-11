import { useEffect, useState } from 'react';
import { GitCompare, RotateCcw, X } from 'lucide-react';
import {
  getPageRevisionChanges,
  listPageRevisions,
  type PageDefinition,
  type PageRevision,
  type PageRevisionChanges,
} from '../adminApi';

const fields: Record<string, string> = {
  pageKey: '页面标识',
  moduleKey: '模块标识',
  name: '页面名称',
  route: '访问路由',
  configJson: '页面配置',
};

function formatValue(key: string, value: unknown) {
  if (value == null) return '—';
  if (typeof value === 'string') {
    if (key !== 'configJson') return value;
    try {
      return JSON.stringify(JSON.parse(value), null, 2);
    } catch {
      return value;
    }
  }
  return JSON.stringify(value, null, 2);
}

export function PageReleaseHistory({
  page,
  pending,
  canRelease,
  onClose,
  onRollback,
}: {
  page: PageDefinition;
  pending: boolean;
  canRelease: boolean;
  onClose: () => void;
  onRollback: (revision: number) => void;
}) {
  const [revisions, setRevisions] = useState<PageRevision[] | null>(null);
  const [from, setFrom] = useState<number>();
  const [to, setTo] = useState<number>();
  const [changes, setChanges] = useState<PageRevisionChanges>();
  const [selected, setSelected] = useState<number>();
  const [error, setError] = useState('');
  const [comparison, setComparison] = useState<{ from: number; to: number }>();

  useEffect(() => {
    const controller = new AbortController();
    listPageRevisions(page.id, controller.signal)
      .then((history) => {
        if (controller.signal.aborted) return;
        setRevisions(history);
        setFrom(history[1]?.revision);
        setTo(history[0]?.revision);
      })
      .catch((failure: Error) => {
        if (!controller.signal.aborted) setError(failure.message || '版本加载失败');
      });
    return () => controller.abort();
  }, [page.id]);

  useEffect(() => {
    if (!comparison) return;
    const controller = new AbortController();
    getPageRevisionChanges(page.id, comparison.from, comparison.to, controller.signal)
      .then((result) => {
        if (!controller.signal.aborted) setChanges(result);
      })
      .catch((failure: Error) => {
        if (!controller.signal.aborted) setError(failure.message || '版本比较失败');
      });
    return () => controller.abort();
  }, [comparison, page.id]);

  function compare() {
    if (from === undefined || to === undefined) return;
    setError('');
    setChanges(undefined);
    setComparison({ from, to });
  }

  return (
    <section className="panel table-panel page-release-history" aria-label={`${page.name}的版本历史`}>
      <div className="panel-head">
        <h3>{page.name}的版本历史</h3>
        <button type="button" className="icon-btn" aria-label="关闭版本历史" onClick={onClose}>
          <X size={16} />
        </button>
      </div>
      {error && <p role="alert">{error}</p>}
      {!revisions && !error && <p role="status">正在加载版本…</p>}
      {revisions?.length === 0 && <p className="muted">暂无版本记录</p>}
      {!!revisions?.length && (
        <>
          <div className="toolbar">
            <label>
              比较起始版本
              <select value={from ?? ''} onChange={(e) => setFrom(Number(e.target.value))}>
                <option value="" disabled>
                  请选择
                </option>
                {revisions.map(({ revision }) => (
                  <option key={revision} value={revision}>
                    {revision}
                  </option>
                ))}
              </select>
            </label>
            <label>
              比较目标版本
              <select value={to ?? ''} onChange={(e) => setTo(Number(e.target.value))}>
                <option value="" disabled>
                  请选择
                </option>
                {revisions.map(({ revision }) => (
                  <option key={revision} value={revision}>
                    {revision}
                  </option>
                ))}
              </select>
            </label>
            <button type="button" className="outline" onClick={compare} disabled={!from || !to || from === to}>
              <GitCompare size={14} /> 比较
            </button>
          </div>
          {comparison && !changes && !error && <p role="status">正在比较版本…</p>}
          {changes && (
            <div className="table-scroll">
              <table aria-label="版本差异">
                <thead>
                  <tr>
                    <th>字段</th>
                    <th>版本 {comparison?.from}</th>
                    <th>版本 {comparison?.to}</th>
                  </tr>
                </thead>
                <tbody>
                  {Object.entries(changes).map(([key, change]) => (
                    <tr key={key}>
                      <th scope="row">{fields[key] || key}</th>
                      <td>
                        <pre>{formatValue(key, change.from)}</pre>
                      </td>
                      <td>
                        <pre>{formatValue(key, change.to)}</pre>
                      </td>
                    </tr>
                  ))}
                  {!Object.keys(changes).length && (
                    <tr>
                      <td colSpan={3}>页面内容一致</td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          )}
          <div className="table-scroll">
            <table aria-label="页面版本">
              <thead>
                <tr>
                  <th>版本</th>
                  <th>状态</th>
                  <th>创建人</th>
                  <th>创建时间</th>
                  {canRelease && <th>操作</th>}
                </tr>
              </thead>
              <tbody>
                {revisions.map(({ revision, stage, createdBy, createdAt }) => (
                  <tr key={revision}>
                    <td>{revision}</td>
                    <td>
                      {revision === page.activeRevision ? '当前发布' : stage === 'PUBLISHED' ? '历史发布' : '草稿'}
                    </td>
                    <td>{createdBy || '—'}</td>
                    <td>{createdAt ? new Date(createdAt).toLocaleString() : '—'}</td>
                    {canRelease && (
                      <td>
                        <button
                          type="button"
                          className="outline"
                          onClick={() => setSelected(revision)}
                          disabled={
                            pending || (revision === page.activeRevision && page.activeRevision === page.draftRevision)
                          }
                        >
                          <RotateCcw size={14} /> 回滚到版本 {revision}
                        </button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
      {selected !== undefined && (
        <div className="toolbar" role="group" aria-label="确认版本回滚">
          <p>
            {page.published
              ? `将版本 ${selected} 发布为新的运行版本并更新草稿。`
              : `将版本 ${selected} 恢复为新的草稿。`}
          </p>
          <button
            type="button"
            className="primary"
            disabled={pending}
            onClick={() => {
              onRollback(selected);
              setSelected(undefined);
            }}
          >
            确认回滚
          </button>
          <button type="button" className="outline" onClick={() => setSelected(undefined)}>
            取消
          </button>
        </div>
      )}
    </section>
  );
}
