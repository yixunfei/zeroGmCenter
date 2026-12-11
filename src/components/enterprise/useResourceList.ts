import { useCallback, useEffect, useRef, useState } from 'react';
import { apiClient } from '../../apiClient';
import { useNotice } from '../../notifications';

export async function resourceRequest<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const result = await apiClient<{ data: T }>(path, {
    method,
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  return result.data;
}

export function useResourceList<T>(path: string) {
  const [items, setItems] = useState<T[]>([]);
  const [loading, setLoading] = useState(false);
  const [actions, setActions] = useState(0);
  const scope = useRef({ path, active: false, epoch: 0, request: 0 });
  const { error, success } = useNotice();
  const reload = useCallback(async () => {
    const current = scope.current;
    if (!current.active || current.path !== path) return;
    const request = ++current.request;
    const epoch = current.epoch;
    const isCurrent = () => current.active && current.epoch === epoch && current.request === request;
    setLoading(true);
    try {
      const result = await resourceRequest<T[]>(path);
      if (isCurrent()) setItems(result);
    } catch (failure) {
      if (isCurrent()) error(failure, '加载失败');
    } finally {
      if (isCurrent()) setLoading(false);
    }
  }, [path, error]);
  useEffect(() => {
    scope.current.path = path;
    scope.current.active = true;
    setItems([]);
    setActions(0);
    void reload();
    return () => {
      scope.current.active = false;
      scope.current.epoch += 1;
    };
  }, [path, reload]);
  const act = async (action: () => Promise<unknown>, message: string) => {
    const epoch = scope.current.epoch;
    const isCurrent = () => scope.current.active && scope.current.epoch === epoch;
    if (!isCurrent() || scope.current.path !== path) return false;
    setActions((count) => count + 1);
    try {
      await action();
      if (!isCurrent()) return false;
      success(message);
      await reload();
      return true;
    } catch (failure) {
      if (isCurrent()) error(failure, '操作失败');
      return false;
    } finally {
      if (isCurrent()) setActions((count) => count - 1);
    }
  };
  return { items, busy: loading || actions > 0, reload, act };
}
