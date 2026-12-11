import { useEffect, useRef, useState } from 'react';
import { saveAdmin, type PageDefinition } from '../adminApi';
import type { ApiError } from '../apiClient';

export type PageDraftValues = Pick<PageDefinition, 'name' | 'pageKey' | 'moduleKey' | 'route' | 'configJson'>;
type SaveState = { status: 'idle' | 'saved' | 'saving' | 'error' | 'conflict'; message?: string };

export function usePageDraft(
  page: PageDefinition | null,
  values: PageDraftValues | null,
  blocked: boolean,
  onSaved: (page: PageDefinition, manual: boolean) => void,
) {
  const [state, setState] = useState<SaveState>({ status: 'idle' });
  const [savedSignature, setSavedSignature] = useState('');
  const active = useRef<AbortController | null>(null);
  const signature = values ? JSON.stringify(values) : '';
  const dirty = !!signature && signature !== savedSignature;

  useEffect(() => () => active.current?.abort(), []);

  async function save(manual: boolean) {
    if (!values || blocked || active.current || state.status === 'conflict') return;
    if (page && !dirty) return;
    const controller = new AbortController();
    active.current = controller;
    setState({ status: 'saving' });
    try {
      const result = await saveAdmin<PageDefinition>(
        'pages',
        { ...values, version: page?.version },
        page?.id,
        controller.signal,
      );
      if (controller.signal.aborted) return;
      if (!result.data || typeof result.data.id !== 'number' || typeof result.data.version !== 'number')
        throw new Error('页面草稿保存结果不可用');
      setSavedSignature(signature);
      setState({ status: 'saved' });
      onSaved(result.data, manual);
    } catch (failure) {
      if (!controller.signal.aborted) {
        const error = failure as ApiError;
        setState({ status: error.status === 409 ? 'conflict' : 'error', message: error.message || '页面草稿保存失败' });
      }
    } finally {
      if (active.current === controller) active.current = null;
    }
  }

  useEffect(() => {
    if (
      blocked ||
      !page ||
      !dirty ||
      !values ||
      state.status === 'conflict' ||
      state.status === 'error' ||
      state.status === 'saving'
    )
      return;
    const timer = window.setTimeout(() => void save(false), 1200);
    return () => window.clearTimeout(timer);
  }, [blocked, page, dirty, signature, state.status]);

  function start(values?: PageDraftValues) {
    setSavedSignature(values ? JSON.stringify(values) : '');
    setState({ status: 'idle' });
  }

  return { state, dirty, start, save: () => void save(true) };
}
