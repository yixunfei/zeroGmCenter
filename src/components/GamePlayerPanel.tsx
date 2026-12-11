import { useEffect, useRef, useState } from 'react';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import {
  gamePlayerCapabilities,
  readGameCharacter,
  type GameCharacter,
  type GamePlayerCapabilities,
} from '../playerApi';
import { GamePlayerAssetPanel } from './GamePlayerAssetPanel';
import { GamePlayerRewardPanel } from './GamePlayerRewardPanel';
import { GamePlayerOperationHistory } from './GamePlayerOperationHistory';
import { GamePlayerReadSource } from './GamePlayerReadSource';
import { GamePlayerCommandReceiptRecovery, ItemGrantReceiptRecovery } from './GamePlayerReceiptRecovery';
import { PageCommandConfirmation, type PageCommandRequest } from './PageCommandConfirmation';
import './game-player.css';

const states: Record<string, string> = {
  ONLINE: '在线',
  OFFLINE: '离线',
  UNKNOWN: '未知',
  ACTIVE: '正常',
  BANNED: '已封禁',
  UNMUTED: '可聊天',
  MUTED: '已禁言',
};

export function GamePlayerPanel({
  receiptScope,
  commandReceiptScope,
  scopeLabel,
}: {
  receiptScope?: string;
  commandReceiptScope?: string;
  scopeLabel?: string;
}) {
  const [draft, setDraft] = useState('');
  const [capabilities, setCapabilities] = useState<GamePlayerCapabilities>();
  const lookup = capabilities?.lookup;
  const [result, setResult] = useState<GameCharacter>();
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [request, setRequest] = useState({ id: '', profile: false, revision: 0 });
  const [reason, setReason] = useState('');
  const [command, setCommand] = useState<PageCommandRequest>();
  const activeRead = useRef<AbortController>(null);
  useEffect(() => {
    const controller = new AbortController();
    activeRead.current = controller;
    const signal = controller.signal;
    const loaded = request.profile
      ? readGameCharacter(request.id, signal).then((value) => {
          if (!signal.aborted) setResult(value);
        })
      : request.id
        ? Promise.resolve()
        : gamePlayerCapabilities(signal).then((value) => {
            if (!signal.aborted) setCapabilities(value);
          });
    loaded
      .catch((failure: Error) => {
        if (!signal.aborted) setError(failure.message);
      })
      .finally(() => {
        if (!signal.aborted) setLoading(false);
      });
    return () => {
      controller.abort();
      if (activeRead.current === controller) activeRead.current = null;
    };
  }, [request]);

  function load(id: string) {
    activeRead.current?.abort();
    setCommand(undefined);
    setReason('');
    setResult(undefined);
    setError('');
    setLoading(true);
    setRequest((previous) => ({ id, profile: !!id && lookup === true, revision: previous.revision + 1 }));
  }

  function previewStatus(target: 'account' | 'chat' | 'kick') {
    if (!result || !reason.trim()) return;
    const actions = {
      account: {
        observation: result.moderation,
        expectedState: result.accountState,
        status: result.accountState === 'ACTIVE' ? 'BANNED' : 'ACTIVE',
        revisionField: 'characterRevision',
      },
      chat: {
        observation: result.chatModeration,
        expectedState: result.chatState,
        status: result.chatState === 'MUTED' ? 'UNMUTED' : 'MUTED',
        revisionField: 'characterRevision',
      },
      kick: {
        observation: result.kickModeration,
        expectedState: result.onlineState,
        status: 'OFFLINE',
        revisionField: 'sessionRevision',
      },
    } as const;
    const { observation, expectedState, status, revisionField } = actions[target];
    const revision = observation?.[revisionField];
    if (!observation || !expectedState || !revision) return;
    const { commandKey, commandVersion, environmentVersion, lookupStamp } = observation;
    const title = {
      ACTIVE: '解禁角色账号',
      BANNED: '封禁角色账号',
      MUTED: '角色禁言',
      UNMUTED: '解除角色禁言',
      OFFLINE: '角色踢下线',
    };
    setCommand({
      key: commandKey,
      version: commandVersion,
      name: title[status],
      requestKey: crypto.randomUUID(),
      payload: {
        characterId: result.characterId,
        environmentVersion,
        lookupStamp,
        [revisionField]: revision,
        expectedState,
        status,
        reason: reason.trim(),
      },
    });
  }

  return (
    <>
      <div className="page-title">
        <div>
          <h1>角色查询</h1>
          {scopeLabel && <p>{scopeLabel}</p>}
        </div>
      </div>
      {receiptScope && <ItemGrantReceiptRecovery scope={receiptScope} />}
      {commandReceiptScope && <GamePlayerCommandReceiptRecovery scope={commandReceiptScope} />}
      <section className="panel" aria-label="游戏角色查询">
        {lookup === false && <p>当前游戏环境尚未配置角色资料查询。</p>}
        {(lookup || capabilities?.history) && (
          <form
            className="toolbar"
            onSubmit={(event) => {
              event.preventDefault();
              if (draft.trim()) load(draft.trim());
            }}
          >
            <label className="search">
              <input
                type="search"
                aria-label="角色 ID"
                placeholder="输入游戏内角色 ID"
                maxLength={100}
                value={draft}
                onChange={(event) => setDraft(event.target.value)}
              />
            </label>
            <button type="submit" className="primary" disabled={!draft.trim()}>
              {lookup ? '查询角色' : '查询操作记录'}
            </button>
          </form>
        )}
        <StatusMessage busy={loading} error={error} retry={() => load(request.id)} />
        {result?.found === false && <p role="status">未找到该角色</p>}
        {result?.receipt && <GamePlayerReadSource receipt={result.receipt} />}
        {result?.found && (
          <div className="detail">
            <h3>{result.name || '角色详情'}</h3>
            <div>
              <span>角色 ID</span>
              <b>{result.characterId}</b>
            </div>
            <div>
              <span>在线状态</span>
              <b>{result.onlineState ? states[result.onlineState] || result.onlineState : '—'}</b>
            </div>
            <div>
              <span>账号状态</span>
              <b>{result.accountState ? states[result.accountState] || result.accountState : '—'}</b>
            </div>
            {result.chatState && (
              <div>
                <span>聊天状态</span>
                <b>{states[result.chatState] || result.chatState}</b>
              </div>
            )}
          </div>
        )}
        {(result?.moderation || result?.chatModeration || result?.kickModeration) && !command && (
          <div>
            <label>
              变更理由 <textarea maxLength={500} value={reason} onChange={(event) => setReason(event.target.value)} />
            </label>
            <div className="toolbar">
              {result.moderation && (
                <button
                  className="outline"
                  disabled={!reason.trim()}
                  type="button"
                  onClick={() => previewStatus('account')}
                >
                  {result.accountState === 'ACTIVE' ? '预览封禁' : '预览解禁'}
                </button>
              )}
              {result.chatModeration && (
                <button
                  className="outline"
                  disabled={!reason.trim()}
                  type="button"
                  onClick={() => previewStatus('chat')}
                >
                  {result.chatState === 'MUTED' ? '预览解除禁言' : '预览禁言'}
                </button>
              )}
              {result.kickModeration && (
                <button
                  className="outline"
                  disabled={!reason.trim()}
                  type="button"
                  onClick={() => previewStatus('kick')}
                >
                  预览踢下线
                </button>
              )}
            </div>
          </div>
        )}
      </section>
      {capabilities?.history && request.id && (
        <GamePlayerOperationHistory key={request.revision} characterId={request.id} />
      )}
      {capabilities?.assets && result?.found && (
        <GamePlayerAssetPanel key={result.characterId} characterId={result.characterId} />
      )}
      {result?.itemGrant && !command && (
        <GamePlayerRewardPanel
          key={result.characterId}
          characterId={result.characterId}
          observation={result.itemGrant}
          receiptScope={receiptScope}
          commandReceiptScope={commandReceiptScope}
        />
      )}
      {command && (
        <PageCommandConfirmation
          request={command}
          receiptScope={commandReceiptScope}
          onClose={() => load(request.id)}
        />
      )}
    </>
  );
}
