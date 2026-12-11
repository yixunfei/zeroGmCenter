import type { GamePlayerReadReceipt } from '../playerApi';

const sources: Record<GamePlayerReadReceipt['source'], string> = {
  GAME_PROFILE: '游戏角色接口',
  GAME_ASSETS: '游戏资产接口',
};

export function GamePlayerReadSource({ receipt }: { receipt: GamePlayerReadReceipt }) {
  const source = sources[receipt.source];
  const receivedAt = new Date(receipt.receivedAt);
  if (!source || Number.isNaN(receivedAt.getTime())) return null;
  return (
    <p className="game-player-read-source">
      来源 {source} · 平台接收时间{' '}
      <time dateTime={receipt.receivedAt}>
        {receivedAt.toLocaleString('zh-CN', { hour12: false, timeZoneName: 'short' })}
      </time>
    </p>
  );
}
