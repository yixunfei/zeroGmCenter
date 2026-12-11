import { hasPermission, type AuthUser } from '../auth';

const changed = 'gmweb:game-player-receipts';
const requestKey = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const activeConfirmations = new Set<string>();

export type GamePlayerReceiptNavigation = { scope: string; requestKey: string; id: string };

export function gamePlayerReceiptIdentity(user: AuthUser | null, game?: number, environment?: number) {
  if (
    user?.tenantId != null &&
    user.username &&
    game != null &&
    environment != null &&
    hasPermission(user, 'command:read')
  )
    return [user.tenantId, user.username, game, environment] as const;
}

export function receiptNavigationFor(state: unknown, scope?: string, id?: string) {
  const receipt = (state as { gamePlayerReceipt?: Partial<GamePlayerReceiptNavigation> } | null)?.gamePlayerReceipt;
  if (scope && id && receipt?.scope === scope && receipt.id === id && typeof receipt.requestKey === 'string')
    return receipt as GamePlayerReceiptNavigation;
}

export function itemGrantReceiptScope(tenant: number, actor: string, game: number, environment: number) {
  return `gmweb.item-grant-receipts:${JSON.stringify([tenant, actor, game, environment])}`;
}

export function playerCommandReceiptScope(tenant: number, actor: string, game: number, environment: number) {
  return `gmweb.player-command-receipts:${JSON.stringify([tenant, actor, game, environment])}`;
}

export function receiptSnapshot(scope: string) {
  try {
    return sessionStorage.getItem(scope) ?? '';
  } catch {
    return '';
  }
}

export function receiptKeys(snapshot: string): string[] {
  try {
    const stored: unknown = JSON.parse(snapshot || '[]');
    return Array.isArray(stored)
      ? [...new Set(stored.filter((key): key is string => typeof key === 'string' && requestKey.test(key)))]
      : [];
  } catch {
    return [];
  }
}

export function pendingReceiptSnapshot(scope: string) {
  return JSON.stringify(
    receiptKeys(receiptSnapshot(scope)).filter((key) => !activeConfirmations.has(`${scope}:${key}`)),
  );
}

export function holdReceipt(scope: string | undefined, key: string) {
  if (!scope) return;
  const id = `${scope}:${key}`;
  activeConfirmations.add(id);
  window.dispatchEvent(new Event(changed));
  return () => {
    activeConfirmations.delete(id);
    window.dispatchEvent(new Event(changed));
  };
}

export function watchReceipts(listener: () => void) {
  window.addEventListener(changed, listener);
  return () => window.removeEventListener(changed, listener);
}

export function rememberReceipt(scope: string | undefined, key: string, pending: boolean) {
  if (!scope || !requestKey.test(key)) return;
  const keys = receiptKeys(receiptSnapshot(scope));
  if (keys.includes(key) === pending) return;
  const next = pending ? [key, ...keys] : keys.filter((value) => value !== key);
  try {
    if (next.length) sessionStorage.setItem(scope, JSON.stringify(next));
    else sessionStorage.removeItem(scope);
    window.dispatchEvent(new Event(changed));
  } catch {
    // Same-page recovery remains available when browser storage is disabled.
  }
}
