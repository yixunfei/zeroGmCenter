import { useEffect, useState } from 'react';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { readGameCharacterAssets, type GameCharacterAssets } from '../playerApi';
import { GamePlayerBalancePreview } from './GamePlayerBalancePreview';
import { GamePlayerReadSource } from './GamePlayerReadSource';

export function GamePlayerAssetPanel({ characterId }: { characterId: string }) {
  const [revision, refresh] = useState(0);
  const [result, setResult] = useState<GameCharacterAssets>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    if (!revision) return;
    const request = new AbortController();
    const { signal } = request;
    readGameCharacterAssets(characterId, signal)
      .then((report) => {
        if (!signal.aborted) setResult(report);
      })
      .catch((failure: Error) => {
        if (!signal.aborted) setError(failure.message);
      })
      .finally(() => {
        if (!signal.aborted) setBusy(false);
      });
    return () => request.abort();
  }, [characterId, revision]);

  function load() {
    setResult(undefined);
    setError('');
    setBusy(true);
    refresh((current) => current + 1);
  }

  return (
    <section className="panel" aria-label="角色资产">
      <div className="toolbar">
        <h3>角色资产</h3>
        <button className="outline" type="button" disabled={busy} onClick={load}>
          {revision ? '刷新资产' : '读取资产'}
        </button>
      </div>
      <StatusMessage busy={busy} error={error} retry={load} />
      {result?.found === false && <p role="status">游戏未返回该角色的资产记录</p>}
      {result?.receipt && <GamePlayerReadSource receipt={result.receipt} />}
      {result?.found && (
        <>
          <h4>余额</h4>
          {result.balances.length ? (
            <div className="game-player-table-scroll">
              <table aria-label="角色余额">
                <thead>
                  <tr>
                    <th>币种</th>
                    <th>金额</th>
                  </tr>
                </thead>
                <tbody>
                  {result.balances.map((balance, index) => (
                    <tr key={index}>
                      <td>{balance.currency ?? '—'}</td>
                      <td>{balance.amount ?? '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <p>无余额记录</p>
          )}
          {result.canPreviewBalance && (
            <GamePlayerBalancePreview
              characterId={result.characterId}
              currencies={result.balances.flatMap(({ currency }) => (currency ? [currency] : []))}
            />
          )}
          <h4>物品</h4>
          {result.items.length ? (
            <div className="game-player-table-scroll">
              <table aria-label="角色物品">
                <thead>
                  <tr>
                    <th>物品 ID</th>
                    <th>名称</th>
                    <th>数量</th>
                  </tr>
                </thead>
                <tbody>
                  {result.items.map((item, index) => (
                    <tr key={index}>
                      <td>{item.itemId ?? '—'}</td>
                      <td>{item.name ?? '—'}</td>
                      <td>{item.quantity ?? '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <p>本次未返回物品</p>
          )}
          {result.itemsTruncated && <p role="status">游戏网关仅返回部分物品。</p>}
        </>
      )}
    </section>
  );
}
