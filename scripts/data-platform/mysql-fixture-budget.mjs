export class DeadlineExceeded extends Error {
  constructor(label) {
    super(`${label}: absolute deadline exceeded`);
    this.name = 'DeadlineExceeded';
  }
}
export function createDeadline({ durationMs = 300000, now = Date.now } = {}) {
  if (!Number.isFinite(durationMs) || durationMs <= 0 || durationMs > 300000)
    throw new Error('deadline duration must be between 1 and 300000ms');
  const expiresAt = now() + durationMs;
  const check = (label = 'operation') => {
    const remaining = expiresAt - now();
    if (remaining <= 0) throw new DeadlineExceeded(label);
    return remaining;
  };
  return { now, expiresAt, check, timeout: (cap, label) => Math.max(1, Math.floor(Math.min(cap, check(label)))) };
}
export async function withinDeadline(budget, label, action) {
  budget.check(label);
  const value = await action();
  budget.check(label);
  return value;
}
