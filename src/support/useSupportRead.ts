import { useEffect, useState } from 'react';

export function useSupportRead<T>(load: (signal: AbortSignal) => Promise<T>) {
  const [generation, setGeneration] = useState(0);
  const [result, setResult] = useState<{ value?: T; error?: string; load: typeof load; generation: number }>();
  useEffect(() => {
    const controller = new AbortController();
    load(controller.signal)
      .then((value) => {
        if (!controller.signal.aborted) setResult({ value, load, generation });
      })
      .catch((error: Error) => {
        if (!controller.signal.aborted) setResult({ error: error.message, load, generation });
      });
    return () => controller.abort();
  }, [load, generation]);
  const current = result?.load === load && result.generation === generation ? result : undefined;
  return { ...current, busy: !current, refresh: () => setGeneration((value) => value + 1) };
}
