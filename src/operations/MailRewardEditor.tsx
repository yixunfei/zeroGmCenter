import { useEffect, useState } from 'react';
import type { GameRewardItem } from '../playerApi';
import { searchMailRewardItems } from './operationsApi';

export type MailRewardAttachment = {
  environmentId: string;
  itemId: string;
  itemRevision: string;
  catalogueStamp: string;
  quantity: number | '';
};

export function MailRewardEditor({
  environmentId,
  attachment,
  json,
  onAttachment,
  onJson,
  onClear,
}: {
  environmentId?: number;
  attachment?: MailRewardAttachment;
  json: string;
  onAttachment: (value: MailRewardAttachment) => void;
  onJson: (text: string) => void;
  onClear: () => void;
}) {
  const [mode, setMode] = useState(attachment ? 'ITEM' : json ? 'JSON' : 'NONE');
  const [search, setSearch] = useState('');
  const [items, setItems] = useState<GameRewardItem[]>([]);
  const [selection, setSelection] = useState<GameRewardItem>();
  const [lookup, setLookup] = useState<'idle' | 'loading' | 'ready' | 'error'>('idle');
  const query = search.trim();

  useEffect(() => {
    if (mode !== 'ITEM' || !environmentId || !query) return;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      setLookup('loading');
      searchMailRewardItems(query, controller.signal)
        .then((data) => {
          if (!controller.signal.aborted) {
            setItems(data);
            setLookup('ready');
          }
        })
        .catch(() => {
          if (!controller.signal.aborted) setLookup('error');
        });
    }, 250);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [environmentId, mode, query]);

  const attach = (item: GameRewardItem | undefined, quantity: number | '') =>
    onAttachment({
      environmentId: environmentId == null ? '' : String(environmentId),
      itemId: item?.id ?? '',
      itemRevision: item?.itemRevision ?? '',
      catalogueStamp: item?.catalogueStamp ?? '',
      quantity,
    });

  return (
    <div className="config-form">
      <label>
        邮件奖励
        <select
          aria-label="邮件奖励"
          value={mode}
          onChange={(event) => {
            const next = event.target.value;
            setMode(next);
            setSelection(undefined);
            setSearch('');
            setItems([]);
            setLookup('idle');
            if (next === 'ITEM') attach(undefined, 1);
            else onClear();
          }}
        >
          <option value="NONE">无奖励</option>
          <option value="ITEM">目录物品</option>
          <option value="JSON">适配器 JSON</option>
        </select>
      </label>
      {mode === 'JSON' && (
        <label>
          奖励（JSON）
          <input
            aria-label="奖励（JSON）"
            value={json}
            placeholder={'{"itemId":"gift-box","quantity":1}'}
            onChange={(event) => onJson(event.target.value)}
          />
        </label>
      )}
      {mode === 'ITEM' && (
        <>
          {!environmentId && <span className="muted">选择游戏和环境后可搜索奖励目录。</span>}
          <label>
            搜索邮件奖励物品
            <input
              type="search"
              aria-label="搜索邮件奖励物品"
              disabled={!environmentId}
              maxLength={200}
              value={search}
              onChange={(event) => {
                if (event.target.value.trim() !== query) {
                  setItems([]);
                  setLookup('idle');
                }
                setSearch(event.target.value);
              }}
            />
          </label>
          <label>
            奖励物品
            <select
              aria-label="奖励物品"
              value={selection?.id ?? ''}
              disabled={!environmentId || lookup === 'loading'}
              onChange={(event) => {
                const item = items.find((option) => option.id === event.target.value);
                setSelection(item);
                attach(item, attachment?.quantity ?? 1);
              }}
            >
              <option value="">请选择物品</option>
              {selection && !items.some((item) => item.id === selection.id) && (
                <option value={selection.id}>
                  {selection.name}（{selection.id}）
                </option>
              )}
              {items.map((item) => (
                <option key={item.id} value={item.id}>
                  {item.name}（{item.id}）
                </option>
              ))}
            </select>
          </label>
          {query && lookup === 'ready' && items.length === 0 && <span className="muted">未找到物品。</span>}
          {lookup === 'error' && <span className="error">奖励目录读取失败，请检查环境绑定或修改搜索词。</span>}
          <label>
            奖励数量
            <input
              type="number"
              aria-label="奖励数量"
              min="1"
              max="1000000"
              step="1"
              value={attachment?.quantity ?? ''}
              onChange={(event) => {
                const value = event.target.value;
                attach(selection, /^\d+$/.test(value) ? Number(value) : '');
              }}
            />
          </label>
        </>
      )}
    </div>
  );
}
