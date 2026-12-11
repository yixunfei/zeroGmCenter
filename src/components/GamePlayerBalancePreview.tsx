import { useCallback, useState } from 'react';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { previewGameCharacterBalance, type BalanceChange } from '../playerApi';
import { GamePlayerReadSource } from './GamePlayerReadSource';
import { useLatestRead } from './useLatestRead';

export function GamePlayerBalancePreview({ characterId, currencies }: { characterId: string; currencies: string[] }) {
  const [currency, setCurrency] = useState(currencies[0] ?? '');
  const [direction, setDirection] = useState<BalanceChange['direction']>('ADD');
  const [amount, setAmount] = useState('');
  const [request, setRequest] = useState<BalanceChange>();

  return (
    <section aria-label="余额调整预览">
      <h4>余额调整预览</h4>
      <form
        className="toolbar game-player-balance-form"
        onSubmit={(event) => {
          event.preventDefault();
          if (currency && amount.trim()) setRequest({ characterId, currency, direction, amount: amount.trim() });
        }}
      >
        <label>
          币种
          <select
            value={currency}
            onChange={(event) => {
              setCurrency(event.target.value);
              setRequest(undefined);
            }}
          >
            {currencies.map((value) => (
              <option key={value} value={value}>
                {value}
              </option>
            ))}
          </select>
        </label>
        <label>
          调整方向
          <select
            value={direction}
            onChange={(event) => {
              setDirection(event.target.value === 'SUBTRACT' ? 'SUBTRACT' : 'ADD');
              setRequest(undefined);
            }}
          >
            <option value="ADD">增加</option>
            <option value="SUBTRACT">扣减</option>
          </select>
        </label>
        <label>
          调整金额
          <input
            inputMode="decimal"
            autoComplete="off"
            maxLength={51}
            value={amount}
            onChange={(event) => {
              setAmount(event.target.value);
              setRequest(undefined);
            }}
            required
          />
        </label>
        <button type="submit" className="outline" disabled={!currency || !amount.trim()}>
          计算预估余额
        </button>
      </form>
      {request && <BalancePreviewResult request={request} />}
    </section>
  );
}

function BalancePreviewResult({ request }: { request: BalanceChange }) {
  const preview = useLatestRead(useCallback((signal) => previewGameCharacterBalance(request, signal), [request]));
  const result = preview.value;
  return (
    <>
      <StatusMessage busy={preview.busy} error={preview.error} retry={preview.refresh} />
      {result && (
        <div aria-live="polite" className="game-player-balance-result">
          <p>
            预览时余额 <b>{result.before}</b> · {result.direction === 'ADD' ? '增加' : '扣减'} {result.amount} ·
            预估余额 <b>{result.after}</b> {result.currency}
          </p>
          {!result.withinAssetRange && (
            <p>{result.after.startsWith('-') ? '预估余额低于零。' : '预估余额超出资产接口的金额范围。'}</p>
          )}
          <GamePlayerReadSource receipt={result.receipt} />
        </div>
      )}
    </>
  );
}
