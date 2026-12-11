import { useCallback, useState } from 'react';
import { LayoutDashboard, Plus, RefreshCw, Search } from 'lucide-react';
import { useNotice } from '../../notifications';
import { useScope } from '../../scope';
import { useRemote } from '../useRemote';
import { EmptyState, StatusMessage } from '../components/Primitives';
import { dashboardCatalog } from './api';
import { VISIBILITY_LABELS } from './labels';
import { DashboardEditor } from './DashboardEditor';
import { DashboardView } from './DashboardView';
import type { Dashboard } from './types';

export function DashboardsPanel() {
  const { gameId, environmentId } = useScope();
  if (!gameId) return <EmptyState title="选择要查看的游戏">看板按游戏和当前数据权限隔离。</EmptyState>;
  return <GameDashboards key={`${gameId}:${environmentId}`} gameId={gameId} />;
}

function GameDashboards({ gameId }: { gameId: number }) {
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<number>();
  const [editor, setEditor] = useState<{ boardId?: number }>();
  const notice = useNotice();
  const catalog = useRemote(useCallback(() => dashboardCatalog(gameId, search, page), [gameId, search, page]));
  const items = catalog.value?.items ?? [];
  const closeEditor = () => setEditor(undefined);
  const onSaved = (board: Dashboard, active: boolean) => {
    if (active) {
      setSelected(board.id);
      closeEditor();
    } else notice.success('先前的看板已保存');
    catalog.refresh();
  };
  const onDeleted = (active: boolean) => {
    if (active) {
      setSelected(undefined);
      closeEditor();
    } else notice.success('先前的看板已删除');
    catalog.refresh();
  };
  return (
    <section className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>看板</h2>
          <p>把保存的查询组合成可刷新的看板。卡片逐张按访问者授权，无权卡片不泄漏任何内容。</p>
        </div>
        <div className="dp-actions">
          <button aria-label="刷新看板目录" onClick={catalog.refresh}>
            <RefreshCw size={17} />
          </button>
          <button aria-label="新建看板" onClick={() => setEditor({})}>
            <Plus size={17} />
            新建看板
          </button>
        </div>
      </div>
      <BoardSearch
        onSearch={(value) => {
          setPage(0);
          setSearch(value);
          setSelected(undefined);
          closeEditor();
        }}
      />
      <StatusMessage busy={catalog.busy} error={catalog.error} retry={catalog.refresh} />
      <div className="dq-library">
        <aside className="dq-library-list" aria-label="看板目录">
          {items.map((board) => (
            <button
              key={board.id}
              aria-current={selected === board.id && !editor ? 'true' : undefined}
              onClick={() => {
                setSelected(board.id);
                closeEditor();
              }}
            >
              <b>
                <LayoutDashboard size={13} />
                {board.name}
              </b>
              <span>
                {board.owner} · {VISIBILITY_LABELS[board.visibility]}
              </span>
            </button>
          ))}
          {!catalog.busy && !items.length && (
            <EmptyState title={search ? '没有匹配的看板' : '还没有看板'}>
              {search ? '调整搜索关键词后重试。' : '新建看板并从查询库添加卡片，保存后新会话可直接恢复。'}
            </EmptyState>
          )}
          <div className="dp-actions">
            <button disabled={!page || catalog.busy} onClick={() => setPage(page - 1)}>
              上一页目录
            </button>
            <button disabled={!catalog.value?.hasMore || catalog.busy} onClick={() => setPage(page + 1)}>
              下一页目录
            </button>
          </div>
          <small className="dp-help">第 {page + 1} 页目录；只显示当前有权访问的看板。</small>
        </aside>
        {editor ? (
          <DashboardEditor
            key={editor.boardId ?? 'create'}
            gameId={gameId}
            boardId={editor.boardId}
            onSaved={onSaved}
            onDeleted={onDeleted}
            onCancel={closeEditor}
          />
        ) : selected ? (
          <DashboardView
            key={selected}
            id={selected}
            gameId={gameId}
            onEdit={() => setEditor({ boardId: selected })}
            onChanged={catalog.refresh}
          />
        ) : (
          <EmptyState title="选择一个看板">打开后可刷新全部卡片；可编辑的看板还能进入编辑。</EmptyState>
        )}
      </div>
    </section>
  );
}

function BoardSearch({ onSearch }: { onSearch: (value: string) => void }) {
  const [draft, setDraft] = useState('');
  return (
    <form
      className="dq-search"
      onSubmit={(event) => {
        event.preventDefault();
        onSearch(draft);
      }}
    >
      <input
        aria-label="搜索看板"
        maxLength={160}
        value={draft}
        onChange={(event) => setDraft(event.target.value)}
        placeholder="按看板名称搜索"
      />
      <button type="submit">
        <Search size={16} />
        搜索
      </button>
    </form>
  );
}
