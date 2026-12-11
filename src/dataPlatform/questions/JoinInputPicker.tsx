import { useCallback, useState } from 'react';
import { Search } from 'lucide-react';
import { InputField, StatusMessage } from '../components/Primitives';
import { useRemote } from '../useRemote';
import { questionCatalog } from './api';
import type { Question } from './types';

type Props = {
  label: string;
  gameId: number;
  value?: Question;
  disabled: boolean;
  onSelect: (query: Question | undefined) => void;
};

export function JoinInputPicker({ label, gameId, value, disabled, onSelect }: Props) {
  const [search, setSearch] = useState('');
  const [draft, setDraft] = useState('');
  const [page, setPage] = useState(0);
  const catalog = useRemote(useCallback(() => questionCatalog(gameId, search, page), [gameId, search, page]));
  const detail = (catalog.value?.items ?? []).filter((query) => !query.definition.aggregation);
  const options = value && !detail.some((query) => query.id === value.id) ? [value, ...detail] : detail;
  return (
    <section className="dq-join-picker" aria-label={label}>
      <form
        className="dq-search"
        onSubmit={(event) => {
          event.preventDefault();
          setPage(0);
          setSearch(draft);
        }}
      >
        <input
          type="search"
          value={draft}
          onChange={(event) => setDraft(event.target.value)}
          placeholder="查询名称"
          aria-label={`搜索${label}`}
          maxLength={160}
          disabled={disabled}
        />
        <button type="submit" aria-label={`搜索${label}目录`} disabled={disabled || catalog.busy}>
          <Search size={16} />
        </button>
      </form>
      <InputField label={label}>
        <select
          value={value?.id ?? ''}
          disabled={disabled || catalog.busy}
          onChange={(event) => onSelect(options.find((query) => String(query.id) === event.target.value))}
        >
          <option value="">选择保存的明细查询</option>
          {options.map((query) => (
            <option value={query.id} key={query.id}>
              {query.name} · {query.owner}
            </option>
          ))}
        </select>
      </InputField>
      <StatusMessage busy={catalog.busy} error={catalog.error} retry={disabled ? undefined : catalog.refresh} />
      {(page > 0 || catalog.value?.hasMore) && (
        <div className="dp-actions">
          <button
            type="button"
            aria-label={`${label}上一页`}
            disabled={disabled || catalog.busy || page === 0}
            onClick={() => setPage(page - 1)}
          >
            上一页
          </button>
          <button
            type="button"
            aria-label={`${label}下一页`}
            disabled={disabled || catalog.busy || !catalog.value?.hasMore}
            onClick={() => setPage(page + 1)}
          >
            下一页
          </button>
        </div>
      )}
    </section>
  );
}
