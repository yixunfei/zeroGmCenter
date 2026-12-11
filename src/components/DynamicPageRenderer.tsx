import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link, useLocation } from 'react-router-dom';
import { hasPermission, useAuth, type AuthUser } from '../auth';
import { useScope } from '../scope';
import {
  canExportPageQuery,
  isCustomPageRoute,
  parsePageSchema,
  type PageComponent,
  type PageSchema,
} from '../pageSchema';
import { matchesCondition } from '../pageFormRules';
import { usePageComponent, type PageQueryRevision } from './usePageComponent';
import { PageCommandConfirmation } from './PageCommandConfirmation';
import { PageDataTable } from './PageDataTable';
import { PageForm } from './PageForm';
import { PageQueryInputs } from './PageQueryInputs';
import { PageOutputContext, type PageOutput } from './PageOutputContext';
import { PageContainer } from './PageContainer';
import { PageQueryChart } from './PageQueryChart';
import { PageQueryRecord } from './PageQueryRecord';
import { PageQueryOutline } from './PageQueryOutline';
import type { ReadResult } from '../dataPlatform/types';
import { readPagePath } from './pageReadPath';
import { SavedQuestionExportPanel } from '../dataPlatform/execution/QuestionExecutionPanel';

type DynamicPage = { name: string; moduleKey: string; configJson: string; route?: string; revision?: number };
function Component({
  component,
  data,
  queryResult,
  loading,
  error,
  actionLoading,
  actionDisabled,
  preview,
  published,
  onRetry,
  onExecute,
}: {
  component: PageComponent;
  data: unknown;
  queryResult?: ReadResult;
  loading: boolean;
  error?: string;
  actionLoading: boolean;
  actionDisabled: boolean;
  preview: boolean;
  published: boolean;
  onRetry: () => void;
  onExecute: (component: PageComponent, params: Record<string, unknown>) => void;
}) {
  const value = readPagePath(data, component.dataPath);
  if (loading)
    return (
      <div className="panel dynamic-component">
        <p className="muted">正在加载{component.title || '组件'}…</p>
      </div>
    );
  if (error)
    return (
      <div className="panel dynamic-error">
        <p>{error}</p>
        <button className="outline" onClick={onRetry}>
          重试
        </button>
      </div>
    );
  if (component.type === 'text')
    return (
      <div className="panel dynamic-component">
        <h3>{component.title}</h3>
        <p>{component.content || ''}</p>
      </div>
    );
  if (component.type === 'stats')
    return (
      <div className="stats dynamic-component">
        {(component.columns?.length
          ? component.columns.map(({ key, label }) => ({
              key,
              label,
              item:
                value && typeof value === 'object' && Object.prototype.hasOwnProperty.call(value, key)
                  ? (value as Record<string, unknown>)[key]
                  : undefined,
            }))
          : Object.entries((value && typeof value === 'object' ? value : data) || {}).map(([key, item]) => ({
              key,
              label: key,
              item,
            }))
        )
          .filter(({ item }) => ['string', 'number', 'boolean'].includes(typeof item))
          .map(({ key, label, item }) => (
            <div className="stat" key={key}>
              <div>
                <span>{label}</span>
                <b>{String(item)}</b>
              </div>
            </div>
          ))}
      </div>
    );
  if (component.type === 'table') return <PageDataTable component={component} value={value} refresh={onRetry} />;
  if (component.type === 'chart')
    return <PageQueryChart component={component} result={queryResult} refresh={onRetry} />;
  if (component.type === 'record')
    return <PageQueryRecord component={component} result={queryResult} preview={preview} refresh={onRetry} />;
  if (component.type === 'outline')
    return <PageQueryOutline component={component} result={queryResult} preview={preview} refresh={onRetry} />;
  if (component.type === 'form')
    return (
      <PageForm
        component={component}
        loading={actionLoading}
        disabled={actionDisabled}
        preview={preview}
        onSubmit={(parameters) => onExecute(component, parameters)}
      />
    );
  if (component.type === 'button' && component.dataSource?.type === 'page') {
    const { pageRoute } = component.dataSource;
    const label = component.title || '打开页面';
    return (
      <div className="panel dynamic-component">
        {published && !preview && isCustomPageRoute(pageRoute) ? (
          <Link className="primary" to={pageRoute}>
            {label}
          </Link>
        ) : (
          <button type="button" className="primary" disabled>
            {label}
          </button>
        )}
      </div>
    );
  }
  if (component.type === 'button')
    return (
      <div className="panel dynamic-component">
        <button
          className="primary"
          disabled={actionLoading || actionDisabled}
          onClick={() => onExecute(component, component.parameters || {})}
        >
          {actionLoading ? '执行中…' : component.title || '执行'}
        </button>
      </div>
    );
  return <div className="panel dynamic-error">不支持的组件类型</div>;
}

function RuntimeComponent({
  component,
  layout,
  scope,
  url,
  preview,
  user,
  scopeKey,
  pageRevision,
}: {
  component: PageComponent;
  layout: PageSchema['layout'];
  scope: Record<string, unknown>;
  url: Record<string, string>;
  preview: boolean;
  user: AuthUser | null;
  scopeKey: string;
  pageRevision?: PageQueryRevision;
}) {
  const [inputs, setInputs] = useState<Record<string, string>>();
  const inputFields = Object.entries(component.dataSource?.queryFilters ?? {})
    .filter(([, binding]) => binding.source === 'input')
    .map(([field]) => field);
  const view = usePageComponent(component, scope, url, preview, pageRevision, inputs);
  const source = component.dataSource;
  const actionAllowed =
    (source?.type === 'module' && !!source.moduleKey) ||
    (source?.type === 'command' &&
      !!source.commandKey &&
      !!user &&
      hasPermission(user, 'command:read') &&
      hasPermission(user, 'command:submit'));
  const columns = layout.columns || 12;
  const tablet = layout.tabletColumns || columns;
  const mobile = layout.mobileColumns || 4;
  return (
    <div
      className="dynamic-grid-item"
      style={
        {
          '--component-span': Math.min(component.layout?.span || columns, columns),
          '--component-tablet-span': Math.min(component.layout?.tabletSpan || tablet, tablet),
          '--component-mobile-span': Math.min(component.layout?.mobileSpan || mobile, mobile),
        } as React.CSSProperties
      }
    >
      {!!inputFields.length && (
        <PageQueryInputs
          title={component.title || '组件'}
          fields={inputFields}
          onApply={setInputs}
          onReset={() => setInputs(undefined)}
        />
      )}
      {component.type === 'container' ? (
        <PageContainer
          title={component.title}
          mode={component.containerMode}
          splitWidth={component.splitWidth}
          children={(component.children ?? []).filter((item) => componentVisible(item, scope, user, preview))}
          render={(items) => (
            <ComponentGrid
              components={items}
              layout={component.childLayout ?? layout}
              scope={scope}
              url={url}
              preview={preview}
              user={user}
              scopeKey={scopeKey}
              pageRevision={pageRevision}
            />
          )}
        />
      ) : (
        <Component
          component={component}
          data={view.data}
          queryResult={view.queryResult}
          loading={!!view.loading}
          error={view.error}
          actionLoading={view.submitting}
          actionDisabled={preview || !actionAllowed || !!view.commandRequest || view.missingCommandOutput}
          preview={preview}
          published={!!pageRevision}
          onRetry={() => void view.load()}
          onExecute={(_component, values) => void view.execute(values)}
        />
      )}
      {view.actionMessage && <p role="status">{view.actionMessage}</p>}
      {!preview &&
        pageRevision &&
        component.exportable === true &&
        canExportPageQuery(component) &&
        !view.loading &&
        !view.error &&
        Array.isArray(view.data) &&
        source?.id &&
        source.version !== undefined && (
          <SavedQuestionExportPanel question={{ id: source.id, version: source.version }} />
        )}
      {!preview && actionAllowed && view.missingCommandOutput && <p role="status">请选择表格中的操作目标</p>}
      {view.commandRequest && actionAllowed && (
        <PageCommandConfirmation
          request={view.commandRequest}
          onClose={view.closeCommand}
          selectionChanged={view.commandOutputChanged}
        />
      )}
    </div>
  );
}

function componentVisible(
  component: PageComponent,
  scope: Record<string, unknown>,
  user: AuthUser | null,
  preview: boolean,
) {
  return (
    preview ||
    ((!component.permissions?.length ||
      (!!user && component.permissions.every((permission) => hasPermission(user, permission)))) &&
      matchesCondition(component.visibleWhen, scope))
  );
}

function ComponentGrid({
  components,
  layout,
  scope,
  url,
  preview,
  user,
  scopeKey,
  pageRevision,
}: {
  components: PageComponent[];
  layout: PageSchema['layout'];
  scope: Record<string, unknown>;
  url: Record<string, string>;
  preview: boolean;
  user: AuthUser | null;
  scopeKey: string;
  pageRevision?: PageQueryRevision;
}) {
  return (
    <div
      className="dynamic-layout"
      style={
        {
          '--layout-columns': layout.columns || 12,
          '--layout-tablet-columns': layout.tabletColumns || layout.columns || 12,
          '--layout-mobile-columns': layout.mobileColumns || 4,
          '--layout-gap': (layout.gap ?? 16) + 'px',
        } as React.CSSProperties
      }
    >
      {components
        .filter((component) => componentVisible(component, scope, user, preview))
        .map((component) => (
          <RuntimeComponent
            key={scopeKey + ':' + component.id + ':' + JSON.stringify(component)}
            component={component}
            layout={layout}
            scope={scope}
            url={url}
            preview={preview}
            user={user}
            scopeKey={scopeKey}
            pageRevision={pageRevision}
          />
        ))}
    </div>
  );
}

export function DynamicPageRenderer({ page, preview = false }: { page: DynamicPage; preview?: boolean }) {
  const location = useLocation();
  const { gameId, environmentId } = useScope();
  const { user } = useAuth();
  const config = useMemo(() => {
    try {
      return parsePageSchema(page.configJson);
    } catch {
      return null;
    }
  }, [page.configJson]);
  const url = useMemo(() => Object.fromEntries(new URLSearchParams(location.search)), [location.search]);
  const scope = useMemo(() => ({ gameId, environmentId }), [gameId, environmentId]);
  const pageRevision = useMemo(
    () => (page.route && page.revision ? { route: page.route, revision: page.revision } : undefined),
    [page.route, page.revision],
  );
  const scopeKey = JSON.stringify([
    gameId,
    environmentId,
    location.pathname,
    location.search,
    preview,
    page.revision,
    user?.username,
    user?.tenantId,
  ]);
  if (!config) return <div className="panel dynamic-error">页面配置格式无效</div>;
  const layout = config.layout;
  return (
    <div className="dynamic-page">
      <div className="page-title">
        <div>
          <h1>{page.name}</h1>
          {config.description && <p>{config.description}</p>}
        </div>
      </div>
      <PageOutputState key={scopeKey}>
        <ComponentGrid
          components={config.components}
          layout={layout}
          scope={scope}
          url={url}
          preview={preview}
          user={user}
          scopeKey={scopeKey}
          pageRevision={pageRevision}
        />
      </PageOutputState>
    </div>
  );
}

function PageOutputState({ children }: { children: React.ReactNode }) {
  const [outputs, setOutputs] = useState<Record<string, PageOutput>>({});
  const select = useCallback((id: string, output?: PageOutput) => {
    setOutputs((current) => {
      if (output) return { ...current, [id]: output };
      if (!Object.prototype.hasOwnProperty.call(current, id)) return current;
      const { [id]: _removed, ...remaining } = current;
      return remaining;
    });
  }, []);
  const value = useMemo(() => ({ outputs, select }), [outputs, select]);
  return <PageOutputContext.Provider value={value}>{children}</PageOutputContext.Provider>;
}
