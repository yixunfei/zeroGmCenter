import type { Connection, ConnectionForm } from '../types';

/**
 * Builds the draft for "复制连接": only non-secret business fields are carried over.
 * Secrets (password) are never copied or echoed, verification state starts fresh
 * (the copy must be re-verified like any new connection) and the version resets to 0.
 */
export function copyDraft(source: Connection): ConnectionForm {
  return {
    name: `${source.name} 副本`,
    description: source.description || '',
    settings: { ...source.settings },
    password: '',
    enabled: source.enabled,
    version: 0,
  };
}
