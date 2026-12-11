import { apiClient } from './apiClient';
import { parseCommandId } from './commandId';

export type PlayerRecord = {
  id?: number | string;
  accountId?: string;
  nickname?: string;
  status?: string;
  level?: number | string;
  gold?: number | string;
};
export type PlayerActivity = { name?: string; time?: string; channel?: string | null; region?: string | null };
export type PlayerOrder = {
  transactionId?: string;
  amount?: string;
  currency?: string;
  status?: string;
  time?: string;
};
export type PlayerHistory<T> = { items: T[]; page: number; hasMore: boolean };
type PlayerList = { items: PlayerRecord[]; total: number; page: number; pageSize: number };
type GameModerationObservation = {
  commandKey: string;
  commandVersion: number;
  environmentVersion: number;
  lookupStamp: string;
  characterRevision?: string;
  sessionRevision?: string;
};
export type GamePlayerReadReceipt = {
  source: 'GAME_PROFILE' | 'GAME_ASSETS';
  receivedAt: string;
  gameId: string;
  environmentId: string;
};
export type GameCharacter = {
  characterId: string;
  found: boolean;
  name?: string;
  onlineState?: string;
  accountState?: string;
  moderation?: GameModerationObservation;
  chatState?: string;
  chatModeration?: GameModerationObservation;
  kickModeration?: GameModerationObservation;
  itemGrant?: GameItemGrantObservation;
  receipt?: GamePlayerReadReceipt;
};
export type GameItemGrantObservation = Omit<GameModerationObservation, 'characterRevision' | 'sessionRevision'> & {
  characterRevision: string;
  maxQuantity: number;
};
export type GameRewardItem = { id: string; name: string; itemRevision: string; catalogueStamp: string };
export type ItemGrantBatchDraft = {
  characterIds: string[];
  itemId: string;
  itemRevision: string;
  catalogueStamp: string;
  quantity: number;
  reason: string;
};
export type ItemGrantBatchPreview = {
  commandKey: string;
  version: number;
  targets: {
    characterId: string;
    characterRevision: string;
    lookupStamp: string;
    environmentVersion: number;
    destinationStamp: string;
  }[];
};
export type ItemGrantBatchConfirmation = { draft: ItemGrantBatchDraft; preview: ItemGrantBatchPreview };
export type ItemGrantTargetResult = {
  taskId: number;
  taskIdText?: string;
  previousTaskId?: number | null;
  previousTaskIdText?: string | null;
  characterId: string;
  itemId: string;
  quantity: number;
  reason: string;
  requestedBy: string;
  status: string;
  operationId: string;
  resultMessage?: string | null;
  canRetry: boolean;
  canReconcileReceipt?: boolean;
};
export type ItemGrantBatch = {
  id: number;
  idText?: string;
  gameId: number;
  environmentId: number;
  submitter: string;
  createdAt: string;
  totals: Record<string, number>;
  targets: ItemGrantTargetResult[];
};
export type GameCharacterAssets = {
  characterId: string;
  found: boolean;
  balances: { currency?: string; amount?: string }[];
  items: { itemId?: string; name?: string; quantity?: string }[];
  itemsTruncated: boolean;
  receipt?: GamePlayerReadReceipt;
  canPreviewBalance?: boolean;
};

export type BalanceChange = {
  characterId: string;
  currency: string;
  direction: 'ADD' | 'SUBTRACT';
  amount: string;
};

export type BalancePreview = BalanceChange & {
  before: string;
  after: string;
  withinAssetRange: boolean;
  receipt: GamePlayerReadReceipt;
};

export type GamePlayerCapabilities = { lookup: boolean; assets: boolean; history: boolean };
export type GamePlayerOperationHistory = {
  items: {
    taskId: string;
    kind: string;
    status: string;
    failedItems: number;
    failureClass?: string | null;
    createdAt: string;
    updatedAt: string;
  }[];
  nextBeforeId?: string | null;
};

export async function gamePlayerCapabilities(signal?: AbortSignal) {
  return (await apiClient<{ data: GamePlayerCapabilities }>('/api/game-players/capabilities', { signal })).data;
}

export async function readGameCharacter(characterId: string, signal?: AbortSignal) {
  const query = new URLSearchParams({ characterId });
  return (await apiClient<{ data: GameCharacter }>(`/api/game-players?${query}`, { signal })).data;
}

export async function gamePlayerOperationHistory(
  characterId: string,
  { beforeId, kind, status }: { beforeId?: string; kind?: string; status?: string },
  signal?: AbortSignal,
) {
  const query = new URLSearchParams({ characterId });
  if (beforeId) query.set('beforeId', beforeId);
  if (kind) query.set('kind', kind);
  if (status) query.set('status', status);
  return (await apiClient<{ data: GamePlayerOperationHistory }>(`/api/game-players/operations?${query}`, { signal }))
    .data;
}

export async function findGamePlayerCommandReceipt(key: string, signal?: AbortSignal) {
  const response = await apiClient<{ data?: { taskId: string } }>('/api/game-players/command-receipt', {
    headers: { 'Idempotency-Key': key },
    signal,
    cache: 'no-store',
  });
  if (!response.data) return undefined;
  const taskId = parseCommandId(response.data.taskId);
  if (!taskId) throw new Error('命令受理编号不可用');
  return { taskId };
}

export async function readGameCharacterAssets(characterId: string, signal?: AbortSignal) {
  const query = new URLSearchParams({ characterId });
  return (await apiClient<{ data: GameCharacterAssets }>(`/api/game-players/assets?${query}`, { signal })).data;
}

export async function previewGameCharacterBalance(change: BalanceChange, signal?: AbortSignal) {
  return (
    await apiClient<{ data: BalancePreview }>('/api/game-players/assets/balance-preview', {
      method: 'POST',
      body: JSON.stringify(change),
      signal,
    })
  ).data;
}

export async function searchGameRewardItems(search: string, signal?: AbortSignal) {
  const query = new URLSearchParams({ q: search });
  return (await apiClient<{ data: GameRewardItem[] }>(`/api/game-players/reward-items?${query}`, { signal })).data;
}

const grantBatches = '/api/game-players/item-grant-batches';

export async function previewItemGrantBatch(draft: ItemGrantBatchDraft, signal?: AbortSignal) {
  return (
    await apiClient<{ data: ItemGrantBatchPreview }>(`${grantBatches}/preview`, {
      method: 'POST',
      body: JSON.stringify(draft),
      signal,
    })
  ).data;
}

export async function submitItemGrantBatch(
  confirmation: ItemGrantBatchConfirmation,
  key: string,
  signal?: AbortSignal,
) {
  return (
    await apiClient<{ data: ItemGrantBatch }>(grantBatches, {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      body: JSON.stringify(confirmation),
      signal,
    })
  ).data;
}

export async function findItemGrantReceipt(key: string, signal?: AbortSignal) {
  const response = await apiClient<{ data?: { batchId: string } }>(`${grantBatches}/receipt`, {
    headers: { 'Idempotency-Key': key },
    signal,
    cache: 'no-store',
  });
  return response.data;
}

export async function getItemGrantBatch(id: string, signal?: AbortSignal) {
  return (await apiClient<{ data: ItemGrantBatch }>(`${grantBatches}/${id}`, { signal })).data;
}

export async function decideItemGrantBatch(id: string, decision: 'approve' | 'reject', reason: string) {
  return (
    await apiClient<{ data: ItemGrantBatch }>(`${grantBatches}/${id}/${decision}`, {
      method: 'POST',
      body: JSON.stringify({ reason }),
    })
  ).data;
}

export async function previewItemGrantRetry(batchId: string, taskId: string, reason: string) {
  return (
    await apiClient<{ data: ItemGrantBatchConfirmation }>(
      `${grantBatches}/${batchId}/targets/${taskId}/retry/preview`,
      { method: 'POST', body: JSON.stringify({ reason }) },
    )
  ).data;
}

export async function submitItemGrantRetry(batchId: string, taskId: string, confirmation: ItemGrantBatchConfirmation) {
  return (
    await apiClient<{ data: ItemGrantBatch }>(`${grantBatches}/${batchId}/targets/${taskId}/retry`, {
      method: 'POST',
      body: JSON.stringify(confirmation),
    })
  ).data;
}

async function read<T>(path: string, signal?: AbortSignal) {
  return (await apiClient<{ data: T }>(`/api/players${path}`, { signal })).data;
}

export function searchPlayers(search: string, page: number, signal?: AbortSignal) {
  return read<PlayerList>(`?${new URLSearchParams({ search, page: String(page), size: '20' })}`, signal);
}
export function readPlayer(id: string, signal?: AbortSignal) {
  return read<PlayerRecord>(`/${encodeURIComponent(id)}`, signal);
}
export function playerActivity(id: string, page: number, signal?: AbortSignal) {
  return read<PlayerHistory<PlayerActivity>>(`/${encodeURIComponent(id)}/activity?page=${page}`, signal);
}
export function playerOrders(id: string, page: number, signal?: AbortSignal) {
  return read<PlayerHistory<PlayerOrder>>(`/${encodeURIComponent(id)}/orders?page=${page}`, signal);
}
