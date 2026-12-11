import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import { executeDataSource, executeModule, readModule, runPageQuery } from '../adminApi';
import { runQuestion } from '../dataPlatform/questions/api';
import type { PageComponent, ParamBinding } from '../pageSchema';
import type { PageCommandRequest } from './PageCommandConfirmation';
import type { ReadResult } from '../dataPlatform/types';
import { PageOutputContext, type PageOutput } from './PageOutputContext';

type Values = Record<string, unknown>;
type View = { data?: unknown; queryResult?: ReadResult; loading?: boolean; error?: string; actionMessage?: string };
export type PageQueryRevision = { route: string; revision: number };
const own = (values: Values, key?: string) =>
  key && Object.prototype.hasOwnProperty.call(values, key) ? values[key] : undefined;

function rowOutput(outputs: Record<string, PageOutput>, componentId?: string, key?: string) {
  return own((own(outputs, componentId) as PageOutput | undefined) ?? {}, key);
}

function resolveParameters(component: PageComponent, scope: Values, url: Values, fields: Values = {}) {
  function value(binding: ParamBinding) {
    if (binding.source === 'static') return binding.value;
    const source = binding.source === 'scope' ? scope : binding.source === 'url' ? url : fields;
    return own(source, binding.key) ?? binding.value;
  }
  return Object.fromEntries(
    Object.entries(component.dataSource?.params || {})
      .filter(([, binding]) => binding.source !== 'output')
      .map(([key, binding]) => [key, value(binding)])
      .filter(([, current]) => current !== undefined && current !== ''),
  );
}

export function usePageComponent(
  component: PageComponent,
  scope: Values,
  url: Values,
  preview: boolean,
  pageRevision?: PageQueryRevision,
  inputs?: Values,
) {
  const [view, setView] = useState<View>({});
  const [submitting, setSubmitting] = useState(false);
  const [commandRequest, setCommandRequest] = useState<PageCommandRequest>();
  const read = useRef<AbortController | null>(null);
  const action = useRef<AbortController | null>(null);
  const source = component.dataSource;
  const usesQueryResult = component.type === 'chart' || component.type === 'record' || component.type === 'outline';
  const readable = component.type === 'stats' || component.type === 'table' || usesQueryResult;
  const output = useContext(PageOutputContext);
  const outputs = output?.outputs ?? {};
  const boundOutputs = Object.fromEntries(
    Object.entries(source?.params ?? {})
      .filter(([, binding]) => binding.source === 'output')
      .map(([name, binding]) => [name, rowOutput(outputs, binding.componentId, binding.key)]),
  );
  const missingCommandOutput = Object.values(boundOutputs).some((value) => value == null || value === '');
  const selectedTarget = Object.keys(boundOutputs).length ? JSON.stringify(boundOutputs) : undefined;
  const entries = Object.entries(source?.queryFilters ?? {}).map(([field, binding]) => {
    const value =
      binding.source === 'static'
        ? binding.value
        : binding.source === 'input'
          ? own(inputs ?? {}, field)
          : binding.source === 'output'
            ? rowOutput(outputs, binding.componentId, binding.key)
            : own(binding.source === 'scope' ? scope : url, binding.key);
    return [field, value] as const;
  });
  const queryValuesJson = entries.length ? JSON.stringify(Object.fromEntries(entries)) : undefined;
  const missingInput = entries.find(([, value]) => value == null || value === '')?.[0];

  const load = useCallback(async () => {
    if (preview || !readable) return;
    read.current?.abort();
    if (missingInput) {
      setView({ actionMessage: `请提供查询参数 ${missingInput}` });
      return;
    }
    const controller = new AbortController();
    read.current = controller;
    setView({ loading: true });
    try {
      const parameters = resolveParameters(component, scope, url);
      let data: unknown;
      if (source?.type === 'datasource' && source.id) {
        data = await executeDataSource(source.id, parameters, controller.signal);
      } else if (source?.type === 'module' && source.moduleKey) {
        data = await readModule(source.moduleKey, parameters, controller.signal);
      } else if (source?.type === 'query' && source.id && source.version !== undefined) {
        if (queryValuesJson && !pageRevision) throw new Error('页面查询参数需要已发布版本');
        const result =
          queryValuesJson && pageRevision
            ? await runPageQuery(
                pageRevision.route,
                pageRevision.revision,
                component.id,
                JSON.parse(queryValuesJson) as Values,
                controller.signal,
              )
            : await runQuestion({ id: source.id, version: source.version }, controller.signal);
        data = component.type === 'stats' ? result.rows[0] : result.rows;
        if (!controller.signal.aborted) {
          setView({
            data,
            queryResult: usesQueryResult ? result : undefined,
            actionMessage:
              component.type === 'chart'
                ? undefined
                : result.truncated
                  ? '查询结果已截断'
                  : result.completeness === 'API_RESPONSE_ONLY'
                    ? '仅显示本次接口返回的数据'
                    : undefined,
          });
        }
        return;
      } else {
        throw new Error('数据来源未配置');
      }
      if (!controller.signal.aborted) setView({ data });
    } catch (failure) {
      if (!controller.signal.aborted) setView({ error: (failure as Error).message || '组件数据加载失败' });
    } finally {
      if (read.current === controller) read.current = null;
    }
  }, [component, preview, readable, scope, source, url, missingInput, pageRevision, queryValuesJson, usesQueryResult]);

  useEffect(() => {
    void load();
    return () => read.current?.abort();
  }, [load]);
  useEffect(() => () => action.current?.abort(), []);

  async function execute(fields: Values) {
    if (preview || action.current || commandRequest || missingCommandOutput) return;
    const bound = resolveParameters(component, scope, url, fields);
    const input = source?.formInputMode === 'bindings' ? bound : { ...bound, ...fields };
    if (source?.type === 'command' && source.commandKey && source.version !== undefined) {
      const payload = Object.fromEntries(
        Object.entries({ ...input, ...boundOutputs }).filter(([, value]) => value !== '' && value !== undefined),
      );
      setCommandRequest({
        key: source.commandKey,
        version: source.version,
        name: source.commandName || source.commandKey,
        payload,
        requestKey: crypto.randomUUID(),
        selectedTarget,
      });
      return;
    }
    if (source?.type !== 'module' || !source.moduleKey) return;
    const controller = new AbortController();
    action.current = controller;
    setSubmitting(true);
    setView({});
    try {
      await executeModule(source.moduleKey, input, crypto.randomUUID(), controller.signal);
      if (!controller.signal.aborted) setView({ actionMessage: '操作已完成' });
    } catch (failure) {
      if (!controller.signal.aborted) setView({ actionMessage: (failure as Error).message || '操作失败' });
    } finally {
      if (action.current === controller) action.current = null;
      if (!controller.signal.aborted) setSubmitting(false);
    }
  }

  return {
    ...view,
    submitting,
    load,
    execute,
    commandRequest,
    missingCommandOutput,
    commandOutputChanged: !!commandRequest && commandRequest.selectedTarget !== selectedTarget,
    closeCommand: () => setCommandRequest(undefined),
  };
}
