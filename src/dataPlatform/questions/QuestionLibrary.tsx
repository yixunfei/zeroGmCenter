import { useCallback, useRef, useState, type Ref } from 'react';
import { RefreshCw, Search, Star } from 'lucide-react';
import { useScope } from '../../scope';
import { useRemote } from '../useRemote';
import { EmptyState, StatusMessage } from '../components/Primitives';
import { questionDirectory, type CatalogPosition } from './api';
import { QuestionDetail } from './QuestionDetail';
import type { Visibility } from './types';

type Selection = { selected?: number; onSelect: (id?: number) => void };

export function QuestionLibrary({ selected, onSelect, focusLibraryTab }: Selection & { focusLibraryTab?: () => void }) {
  const { gameId, environmentId } = useScope();
  if (!gameId) {
    if (selected)
      return (
        <QuestionDetail
          key={selected}
          id={selected}
          onChanged={() => {}}
          onDeleted={(hadFocus) => {
            if (hadFocus) focusLibraryTab?.();
            onSelect();
          }}
          onCopySaved={onSelect}
        />
      );
    return <EmptyState title="选择要查看的游戏">查询库按项目和共享范围显示。</EmptyState>;
  }
  return (
    <GameQuestionLibrary key={`${gameId}:${environmentId}`} gameId={gameId} selected={selected} onSelect={onSelect} />
  );
}
function GameQuestionLibrary({ gameId, selected, onSelect }: Selection & { gameId: number }) {
  const searchInput = useRef<HTMLInputElement>(null);
  const [search, setSearch] = useState('');
  const [positions, setPositions] = useState<CatalogPosition[]>([]);
  const page = positions.length;
  const before = positions[page - 1];
  const [favoriteOnly, setFavoriteOnly] = useState(false);
  const [detailRevision, setDetailRevision] = useState(0);
  const [visibility, setVisibility] = useState<Visibility | ''>('');
  const catalog = useRemote(
    useCallback(
      () => questionDirectory(gameId, search, page, favoriteOnly, visibility, before),
      [gameId, search, page, favoriteOnly, visibility, before],
    ),
  );
  const items = catalog.value?.items || [];
  return (
    <section className="dp-workspace">
      <div className="dp-section-head">
        <div>
          <h2>查询库</h2>
        </div>
        <button
          aria-label="刷新查询库"
          onClick={() => {
            catalog.refresh();
            setDetailRevision((previous) => previous + 1);
          }}
        >
          <RefreshCw size={17} />
        </button>
      </div>
      <QuestionSearch
        inputRef={searchInput}
        onSearch={(value) => {
          setPositions([]);
          setSearch(value);
          if (selected) onSelect();
        }}
      />
      <div className="dp-actions">
        <label>
          可见性
          <select
            value={visibility}
            onChange={(event) => {
              setVisibility(event.target.value as Visibility | '');
              setPositions([]);
              if (selected) onSelect();
            }}
          >
            <option value="">全部可见性</option>
            <option value="PRIVATE">个人</option>
            <option value="TEAM">团队</option>
            <option value="PROJECT">项目共享</option>
          </select>
        </label>
        <label className="dp-check">
          <input
            type="checkbox"
            checked={favoriteOnly}
            onChange={(event) => {
              setFavoriteOnly(event.target.checked);
              setPositions([]);
              if (selected) onSelect();
            }}
          />
          仅显示我的收藏
        </label>
      </div>
      <StatusMessage busy={catalog.busy} error={catalog.error} retry={catalog.refresh} />
      <div className="dq-library">
        <aside className="dq-library-list" aria-label="保存的查询目录">
          {items.map((question) => (
            <button
              key={question.id}
              aria-current={selected === question.id ? 'true' : undefined}
              onClick={() => onSelect(question.id)}
            >
              <b>
                {question.favorite && <Star size={13} fill="currentColor" />}
                {question.name}
              </b>
              <span>
                {question.owner} ·{' '}
                {question.visibility === 'PRIVATE' ? '个人' : question.visibility === 'TEAM' ? '团队' : '项目共享'}
              </span>
              <span>
                版本 {question.version + 1} ·{' '}
                {question.available ? (question.kind === 'AGGREGATE' ? '分组统计' : '明细') : '数据不可用'} ·{' '}
                <time dateTime={question.updatedAt}>{new Date(question.updatedAt).toLocaleDateString()}</time>
              </span>
            </button>
          ))}
          {!catalog.busy && !items.length && (
            <EmptyState title="当前页没有可访问的查询">可新建并保存查询，或调整搜索及范围。</EmptyState>
          )}
          <div className="dp-actions">
            <button disabled={!page || catalog.busy} onClick={() => setPositions(positions.slice(0, -1))}>
              上一页目录
            </button>
            <button
              disabled={!catalog.value?.hasMore || !items.length || catalog.busy}
              onClick={() => {
                const { id, updatedAt } = items[items.length - 1];
                setPositions([...positions, { id, updatedAt }]);
              }}
            >
              下一页目录
            </button>
          </div>
          <small className="dp-help">第 {page + 1} 页目录</small>
        </aside>
        {selected ? (
          <QuestionDetail
            key={`${selected}:${detailRevision}`}
            id={selected}
            onCopySaved={(id) => {
              catalog.refresh();
              onSelect(id);
            }}
            onChanged={catalog.refresh}
            onDeleted={(hadFocus) => {
              if (hadFocus) searchInput.current?.focus();
              onSelect();
              catalog.refresh();
            }}
          />
        ) : (
          <EmptyState title="选择一个保存的查询">打开后可检查配置、运行、收藏或另存副本。</EmptyState>
        )}
      </div>
    </section>
  );
}
function QuestionSearch({
  inputRef,
  onSearch,
}: {
  inputRef: Ref<HTMLInputElement>;
  onSearch: (value: string) => void;
}) {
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
        ref={inputRef}
        aria-label="搜索保存的查询"
        maxLength={160}
        value={draft}
        onChange={(event) => setDraft(event.target.value)}
        placeholder="按查询名称搜索"
      />
      <button type="submit">
        <Search size={16} />
        搜索
      </button>
    </form>
  );
}
