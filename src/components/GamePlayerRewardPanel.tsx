import { useEffect, useState } from 'react';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import {
  type GameItemGrantObservation,
  type GameRewardItem,
  type ItemGrantBatchDraft,
  type ItemGrantBatchPreview,
  searchGameRewardItems,
} from '../playerApi';
import { ItemGrantBatchConfirmation } from './ItemGrantBatchConfirmation';
import { PageCommandConfirmation, type PageCommandRequest } from './PageCommandConfirmation';

type BatchAttempt = { draft: ItemGrantBatchDraft; key: string; resumePreview?: ItemGrantBatchPreview };

export function GamePlayerRewardPanel({
  characterId,
  observation,
  receiptScope,
  commandReceiptScope,
}: {
  characterId: string;
  observation: GameItemGrantObservation;
  receiptScope?: string;
  commandReceiptScope?: string;
}) {
  const [search, setSearch] = useState('');
  const [request, setRequest] = useState<{ query: string }>();
  const [items, setItems] = useState<GameRewardItem[]>();
  const [selected, setSelected] = useState('');
  const [quantity, setQuantity] = useState('1');
  const [reason, setReason] = useState('');
  const [additional, setAdditional] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirmation, setConfirmation] = useState<PageCommandRequest>();
  const [batch, setBatch] = useState<BatchAttempt & { fingerprint: string }>();
  const [unconfirmedBatches, setUnconfirmedBatches] = useState(() => new Map<string, BatchAttempt>());
  useEffect(() => {
    if (!request) return;
    const controller = new AbortController();
    const { signal } = controller;
    searchGameRewardItems(request.query, signal)
      .then((values) => {
        if (!signal.aborted) setItems(values);
      })
      .catch((failure: Error) => {
        if (!signal.aborted) setError(failure.message);
      })
      .finally(() => {
        if (!signal.aborted) setBusy(false);
      });
    return () => controller.abort();
  }, [request]);

  const item = items?.find(({ id }) => id === selected);
  const count = Number(quantity);
  const targets = [
    characterId,
    ...additional
      .split(/\r?\n/)
      .map((id) => id.trim())
      .filter(Boolean),
  ];
  const validTargets =
    targets.length <= 10 && new Set(targets).size === targets.length && targets.every((id) => id.length <= 100);
  const valid =
    !!item &&
    /^\d+$/.test(quantity) &&
    count >= 1 &&
    count <= observation.maxQuantity &&
    !!reason.trim() &&
    validTargets;
  const batchDraft =
    valid && item && targets.length > 1
      ? {
          characterIds: targets,
          itemId: item.id,
          itemRevision: item.itemRevision,
          catalogueStamp: item.catalogueStamp,
          quantity: count,
          reason: reason.trim(),
        }
      : undefined;
  const batchFingerprint = batchDraft
    ? JSON.stringify([batchDraft.characterIds, batchDraft.itemId, batchDraft.quantity, batchDraft.reason])
    : undefined;
  const unconfirmedBatch = batchFingerprint ? unconfirmedBatches.get(batchFingerprint) : undefined;
  function find() {
    setBusy(true);
    setError('');
    setSelected('');
    setItems(undefined);
    setRequest({ query: search.trim() });
  }

  function preview() {
    if (!valid || !item) return;
    if (batchDraft && batchFingerprint) {
      setBatch({
        fingerprint: batchFingerprint,
        ...(unconfirmedBatch ?? { draft: batchDraft, key: crypto.randomUUID() }),
      });
      return;
    }
    const { commandKey, commandVersion, environmentVersion, lookupStamp, characterRevision } = observation;
    setConfirmation({
      key: commandKey,
      version: commandVersion,
      name: '角色物品发放',
      requestKey: crypto.randomUUID(),
      payload: {
        characterId,
        characterRevision,
        environmentVersion,
        lookupStamp,
        itemId: item.id,
        itemRevision: item.itemRevision,
        catalogueStamp: item.catalogueStamp,
        quantity: count,
        reason: reason.trim(),
      },
    });
  }

  if (confirmation) {
    return (
      <PageCommandConfirmation
        request={confirmation}
        receiptScope={commandReceiptScope}
        onClose={() => setConfirmation(undefined)}
      />
    );
  }
  if (batch)
    return (
      <ItemGrantBatchConfirmation
        draft={batch.draft}
        requestKey={batch.key}
        receiptScope={receiptScope}
        resumePreview={batch.resumePreview}
        onClose={(resumePreview) => {
          setUnconfirmedBatches((previous) => {
            const next = new Map(previous);
            if (resumePreview) next.set(batch.fingerprint, { draft: batch.draft, key: batch.key, resumePreview });
            else next.delete(batch.fingerprint);
            return next;
          });
          setBatch(undefined);
        }}
      />
    );

  return (
    <section className="panel config-form" aria-label="物品发放">
      <h3>物品发放</h3>
      <form
        className="toolbar"
        onSubmit={(event) => {
          event.preventDefault();
          find();
        }}
      >
        <label>
          搜索发奖物品
          <input type="search" maxLength={100} value={search} onChange={(event) => setSearch(event.target.value)} />
        </label>
        <button type="submit" className="outline" disabled={busy}>
          搜索物品
        </button>
      </form>
      <StatusMessage busy={busy} error={error} retry={find} />
      {items?.length === 0 && <p role="status">未找到匹配的物品</p>}
      {!!items?.length && (
        <label>
          发放物品
          <select aria-label="发放物品" value={selected} onChange={(event) => setSelected(event.target.value)}>
            <option value="">选择物品</option>
            {items.map(({ id, name }) => (
              <option value={id} key={id}>
                {name} · {id}
              </option>
            ))}
          </select>
        </label>
      )}
      <label>
        发放数量
        <input
          aria-label="发放数量"
          type="number"
          step="1"
          min="1"
          max={observation.maxQuantity}
          value={quantity}
          onChange={(event) => setQuantity(event.target.value)}
        />
      </label>
      <small>单次最多发放 {observation.maxQuantity} 件</small>
      <label>
        发放原因
        <textarea maxLength={500} value={reason} onChange={(event) => setReason(event.target.value)} />
      </label>
      <label>
        其他角色 ID（每行一个）
        <textarea maxLength={950} value={additional} onChange={(event) => setAdditional(event.target.value)} />
      </label>
      {!validTargets && <p role="alert">每批最多 10 个角色，角色 ID 不可重复。</p>}
      <div className="toolbar">
        <button type="button" className="primary" onClick={preview} disabled={!valid || busy}>
          {unconfirmedBatch ? '恢复批次发放确认' : targets.length > 1 ? '预览批次发放' : '预览物品发放'}
        </button>
      </div>
    </section>
  );
}
