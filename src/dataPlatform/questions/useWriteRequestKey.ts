import { useRef } from 'react';

export function useWriteRequestKey() {
  const attempts = useRef(new Map<string, string>());
  const keyOf = (payload: unknown) => {
    const fingerprint = JSON.stringify(payload);
    const existing = attempts.current.get(fingerprint);
    if (existing) return existing;
    const key =
      crypto.randomUUID?.() ??
      Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, '0')).join('');
    const oldest = attempts.current.keys().next().value;
    if (attempts.current.size >= 32 && oldest !== undefined) attempts.current.delete(oldest);
    attempts.current.set(fingerprint, key);
    return key;
  };
  return {
    keyOf,
    clear: (payload: unknown) => {
      attempts.current.delete(JSON.stringify(payload));
    },
  };
}
