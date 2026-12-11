import type { CardState, CardStatus } from './types';

export const VISIBILITY_LABELS = { PRIVATE: '个人', TEAM: '团队', PROJECT: '项目共享' } as const;

export const CARD_STATUS_LABELS: Record<CardStatus, string> = {
  OK: '正常',
  FORBIDDEN: '无权运行',
  DRIFTED: '查询已更新',
  DELETED: '查询已删除',
  FAILED: '执行失败',
  TIMEOUT: '执行超时',
};

/** Placeholder text for cards the viewer may not see; metadata is withheld server-side. */
export const CARD_STATE_LABELS: Record<Exclude<CardState, 'READABLE'>, string> = {
  FORBIDDEN: '无权访问的卡片',
  DELETED: '引用的查询已删除',
};
