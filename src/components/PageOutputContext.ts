import { createContext } from 'react';

export type PageOutputValue = string | number | boolean;
export type PageOutput = Record<string, PageOutputValue | PageOutputValue[]>;
export const PageOutputContext = createContext<{
  outputs: Record<string, PageOutput>;
  select: (id: string, output?: PageOutput) => void;
} | null>(null);
