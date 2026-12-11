import { useState } from 'react';
import type { PageSchema } from '../pageSchema';

const maxHistory = 50;
type History = { past: PageSchema[]; present: PageSchema; future: PageSchema[] };
const initial = (present: PageSchema): History => ({ past: [], present, future: [] });

export function usePageSchemaHistory(starter: PageSchema) {
  const [history, setHistory] = useState(() => initial(starter));
  return {
    schema: history.present,
    canUndo: !!history.past.length,
    canRedo: !!history.future.length,
    reset: (present: PageSchema) => setHistory(initial(present)),
    change: (present: PageSchema) =>
      setHistory(({ past, present: previous }) => ({
        past: [...past, previous].slice(-maxHistory),
        present,
        future: [],
      })),
    undo: () =>
      setHistory(({ past, present, future }) =>
        past.length
          ? { past: past.slice(0, -1), present: past[past.length - 1], future: [present, ...future] }
          : { past, present, future },
      ),
    redo: () =>
      setHistory(({ past, present, future }) =>
        future.length
          ? { past: [...past, present], present: future[0], future: future.slice(1) }
          : { past, present, future },
      ),
  };
}
