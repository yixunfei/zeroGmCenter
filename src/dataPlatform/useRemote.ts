import { useCallback, useEffect, useState } from 'react';

export function useRemote<T>(load: () => Promise<T>) {
  const [value, setValue] = useState<T>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(true);
  const [revision, setRevision] = useState(0);
  const refresh = useCallback(() => {
    setValue(undefined);
    setBusy(true);
    setRevision((current) => current + 1);
  }, []);
  useEffect(() => {
    let active = true;
    setBusy(true);
    setError('');
    setValue(undefined);
    load()
      .then((value) => {
        if (active) setValue(value);
      })
      .catch((error: unknown) => {
        if (active) setError(error instanceof Error ? error.message : '加载失败');
      })
      .finally(() => {
        if (active) setBusy(false);
      });
    return () => {
      active = false;
    };
  }, [load, revision]);
  return { value, error, busy, refresh };
}
