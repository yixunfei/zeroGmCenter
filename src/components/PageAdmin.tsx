import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { BookOpen, Eye, History, Plus, Save, Trash2, Upload, Power } from 'lucide-react';
import { listAdmin, toggleAdmin, type PageDefinition } from '../adminApi';
import { hasPermission, useAuth } from '../auth';
import { useNotice } from '../notifications';
import { DynamicPageRenderer } from './DynamicPageRenderer';
import { PageCommandBinding } from './PageCommandBinding';
import { PageFieldRulesEditor } from './PageFieldRulesEditor';
import { PageFieldRemoteEditor } from './PageFieldRemoteEditor';
import { PageRepeatableEditor } from './PageRepeatableEditor';
import { PageParameterBindingsEditor } from './PageParameterBindingsEditor';
import { PageBuilderCanvas } from './PageBuilderCanvas';
import { usePageSchemaHistory } from './usePageSchemaHistory';
import { applyPageAsset, componentEntries, updateComponent } from '../pageTree';
import { PageAssetLibrary, type PageAssetApplication } from './PageAssetLibrary';
import { PageQueryBinding } from './PageQueryBinding';
import { PageReleaseHistory } from './PageReleaseHistory';
import { usePageRelease } from './usePageRelease';
import { usePageDraft } from './usePageDraft';
import { DEFAULT_MONEY_PLACES } from '../pageNumericFields';
import { staticChoice } from '../pageChoiceFields';
import type { DateRangeMode } from '../pageDateRanges';
import {
  COMPONENT_REGISTRY,
  PAGE_CONTAINER_LABELS,
  PAGE_RECORD_LABELS,
  PAGE_SPLIT_WIDTHS,
  canExportPageQuery,
  createComponent,
  isCustomPageRoute,
  parsePageSchema,
  serializePageSchema,
  templates,
  validatePageSchema,
  type DataSourceRef,
  type PageColumn,
  type PageContainerMode,
  type PageComponent,
  type PageField,
  type PageRecordMode,
  type PageSplitWidth,
  type PageSchema,
} from '../pageSchema';

const starterSchema: PageSchema = {
  version: 1,
  description: '配置驱动页面',
  layout: { columns: 12, gap: 16 },
  components: [createComponent('text')],
};
const starter = serializePageSchema(starterSchema);

function ComponentEditor({
  component,
  components,
  linkPages,
  onChange,
}: {
  component: PageComponent;
  components: PageComponent[];
  linkPages: PageDefinition[];
  onChange: (next: PageComponent) => void;
}) {
  const set = (patch: Partial<PageComponent>) => onChange({ ...component, ...patch });
  const updateField = (index: number, patch: Partial<PageField>) => {
    const fields = [...(component.fields || [])];
    fields[index] = { ...fields[index], ...patch };
    set({ fields });
  };
  const updateColumn = (index: number, patch: Partial<PageColumn>) => {
    const columns = [...(component.columns || [])];
    columns[index] = { ...columns[index], ...patch };
    set({ columns });
  };
  return (
    <div className="config-form">
      <label>
        组件标题
        <input value={component.title || ''} onChange={(e) => set({ title: e.target.value })} />
      </label>
      {component.type === 'text' && (
        <label>
          说明内容
          <textarea rows={4} value={component.content || ''} onChange={(e) => set({ content: e.target.value })} />
        </label>
      )}
      {component.type === 'record' && (
        <label>
          记录展示方式
          <select
            aria-label="记录展示方式"
            value={component.recordMode}
            onChange={(event) => {
              const recordMode = event.target.value as PageRecordMode;
              set({
                recordMode,
                columns: recordMode === 'details' ? component.columns : component.columns?.slice(0, 1),
              });
            }}
          >
            {Object.entries(PAGE_RECORD_LABELS).map(([mode, label]) => (
              <option key={mode} value={mode}>
                {label}
              </option>
            ))}
          </select>
        </label>
      )}
      {component.type !== 'text' && component.type !== 'container' && (
        <>
          <label>
            数据来源
            <select
              aria-label="数据来源"
              value={component.dataSource?.type || ''}
              onChange={(e) =>
                set({
                  dataPath: e.target.value === 'query' ? undefined : component.dataPath,
                  columns: e.target.value === 'query' ? [] : component.columns,
                  outputColumns: undefined,
                  outputSelection: undefined,
                  dataSource: e.target.value
                    ? {
                        type: e.target.value as DataSourceRef['type'],
                        moduleKey: e.target.value === 'module' ? component.dataSource?.moduleKey || '' : undefined,
                        id: e.target.value === 'datasource' ? component.dataSource?.id : undefined,
                      }
                    : undefined,
                })
              }
            >
              <option value="">请选择</option>
              {!['chart', 'record', 'outline'].includes(component.type) && <option value="module">模块 API</option>}
              {(component.type === 'stats' || component.type === 'table') && (
                <>
                  <option value="datasource">数据库/数据源</option>
                  <option value="query">保存的查询</option>
                </>
              )}
              {['chart', 'record', 'outline'].includes(component.type) && <option value="query">保存的查询</option>}
              {component.type === 'form' && <option value="command">已发布命令</option>}
              {component.type === 'button' && <option value="page">跳转页面</option>}
              {component.dataSource?.type === 'datasource' &&
                (component.type === 'form' || component.type === 'button') && (
                  <option value="datasource" disabled>
                    数据库/数据源
                  </option>
                )}
            </select>
          </label>
          {component.dataSource?.type === 'module' && (
            <label>
              模块标识
              <input
                value={component.dataSource.moduleKey || ''}
                placeholder="例如 players"
                onChange={(e) => set({ dataSource: { ...component.dataSource!, moduleKey: e.target.value } })}
              />
            </label>
          )}
          {component.dataSource?.type === 'datasource' && (
            <label>
              数据源 ID
              <input
                type="number"
                value={component.dataSource.id || ''}
                onChange={(e) =>
                  set({ dataSource: { ...component.dataSource!, id: Number(e.target.value) || undefined } })
                }
              />
            </label>
          )}
          {component.dataSource?.type === 'query' ? (
            <PageQueryBinding component={component} components={components} onChange={onChange} />
          ) : component.dataSource?.type === 'command' ? (
            <PageCommandBinding component={component} onChange={onChange} />
          ) : component.dataSource?.type === 'page' ? (
            <label>
              跳转页面
              <select
                aria-label="跳转页面"
                value={component.dataSource.pageRoute ?? ''}
                onChange={(event) => set({ dataSource: { type: 'page', pageRoute: event.target.value } })}
              >
                <option value="">选择已发布的自定义页面</option>
                {component.dataSource.pageRoute &&
                  !linkPages.some(({ route }) => route === component.dataSource?.pageRoute) && (
                    <option value={component.dataSource.pageRoute}>{component.dataSource.pageRoute}</option>
                  )}
                {linkPages.map((page) => (
                  <option key={page.id} value={page.route}>
                    {page.name}（{page.route}）
                  </option>
                ))}
              </select>
            </label>
          ) : (
            <label>
              数据路径
              <input
                value={component.dataPath || ''}
                placeholder="例如 items"
                onChange={(e) => set({ dataPath: e.target.value })}
              />
            </label>
          )}
          {component.dataSource && !['query', 'page'].includes(component.dataSource.type) && (
            <PageParameterBindingsEditor
              source={component.dataSource}
              fields={component.type === 'form' ? (component.fields ?? []) : undefined}
              outputs={
                component.type === 'form' && component.dataSource.type === 'command'
                  ? components.filter((item) => item.id !== component.id && item.outputColumns?.length)
                  : undefined
              }
              onChange={(patch) => set({ dataSource: { ...component.dataSource!, ...patch } })}
            />
          )}
        </>
      )}
      {component.type === 'container' && (
        <>
          <label>
            容器展示方式
            <select
              aria-label="容器展示方式"
              value={component.containerMode ?? 'grid'}
              onChange={(event) => {
                const containerMode = event.target.value as PageContainerMode;
                set({ containerMode, splitWidth: containerMode === 'split' ? component.splitWidth : undefined });
              }}
            >
              {Object.entries(PAGE_CONTAINER_LABELS).map(([mode, label]) => (
                <option key={mode} value={mode}>
                  {label}
                </option>
              ))}
            </select>
          </label>
          {component.containerMode === 'split' && (
            <label>
              容器分栏比例
              <select
                aria-label="容器分栏比例"
                value={component.splitWidth ?? 'equal'}
                onChange={(event) => set({ splitWidth: event.target.value as PageSplitWidth })}
              >
                {Object.entries(PAGE_SPLIT_WIDTHS).map(([width, label]) => (
                  <option key={width} value={width}>
                    {label}
                  </option>
                ))}
              </select>
              <small className="muted">首个可见子组件位于左栏，其余位于右栏。</small>
            </label>
          )}
          <div className="inline-fields">
            {(['columns', 'tabletColumns', 'mobileColumns'] as const).map((key) => (
              <label key={key}>
                {key === 'columns' ? '容器桌面列数' : key === 'tabletColumns' ? '容器平板列数' : '容器移动列数'}
                <input
                  type="number"
                  min="1"
                  max="24"
                  value={component.childLayout?.[key] ?? 12}
                  onChange={(event) =>
                    set({
                      childLayout: { columns: 12, ...component.childLayout, [key]: Number(event.target.value) || 1 },
                    })
                  }
                />
              </label>
            ))}
          </div>
        </>
      )}
      <div className="inline-fields">
        <label>
          桌面跨度
          <input
            type="number"
            min="1"
            max="24"
            value={component.layout?.span || 12}
            onChange={(e) => set({ layout: { ...component.layout, span: Number(e.target.value) || 12 } })}
          />
        </label>
        <label>
          平板跨度
          <input
            type="number"
            min="1"
            max="24"
            value={component.layout?.tabletSpan || 12}
            onChange={(e) => set({ layout: { ...component.layout, tabletSpan: Number(e.target.value) || 12 } })}
          />
        </label>
        <label>
          移动跨度
          <input
            type="number"
            min="1"
            max="24"
            value={component.layout?.mobileSpan || 12}
            onChange={(e) => set({ layout: { ...component.layout, mobileSpan: Number(e.target.value) || 12 } })}
          />
        </label>
      </div>
      {component.type === 'table' && (
        <fieldset className="nested-editor">
          <legend>表格交互</legend>
          {(
            [
              ['refreshable', '刷新'],
              ['sortable', '列排序'],
              ['filterable', '筛选当前结果'],
              ['pagination', '分页'],
            ] as const
          ).map(([key, label]) => (
            <label key={key} className="checkbox-label">
              <input
                type="checkbox"
                checked={!!component[key]}
                onChange={(event) => set({ [key]: event.target.checked })}
              />
              {label}
            </label>
          ))}
          {(canExportPageQuery(component) || component.exportable) && (
            <label className="checkbox-label">
              <input
                type="checkbox"
                checked={component.exportable === true}
                onChange={(event) => set({ exportable: event.target.checked })}
              />
              申请保存查询导出
            </label>
          )}
          {component.pagination && (
            <label>
              每页行数
              <input
                type="number"
                min="1"
                max="200"
                value={component.pageSize ?? 20}
                onChange={(event) => set({ pageSize: Number(event.target.value) || 20 })}
              />
            </label>
          )}
        </fieldset>
      )}
      {component.type === 'table' && !!component.columns?.length && (
        <fieldset className="nested-editor">
          <legend>列格式</legend>
          {component.columns.map((column, index) => (
            <label key={index}>
              {column.label || column.key || `列 ${index + 1}`}
              <select
                aria-label={`列 ${index + 1} 格式`}
                value={column.format ?? 'text'}
                onChange={(event) => updateColumn(index, { format: event.target.value as typeof column.format })}
              >
                <option value="text">文本</option>
                <option value="number">数值</option>
                <option value="datetime">日期时间</option>
                <option value="boolean">布尔</option>
              </select>
            </label>
          ))}
        </fieldset>
      )}
      {component.type === 'table' && component.dataSource?.type !== 'query' && (
        <div className="nested-editor">
          <div className="panel-head">
            <b>表格列</b>
            <button
              type="button"
              className="outline"
              onClick={() => set({ columns: [...(component.columns || []), { key: '', label: '' }] })}
            >
              <Plus size={14} />
              添加列
            </button>
          </div>
          {(component.columns || []).map((column, index) => (
            <div className="inline-fields" key={index}>
              <input
                placeholder="字段 key"
                value={column.key}
                onChange={(e) => updateColumn(index, { key: e.target.value })}
              />
              <input
                placeholder="显示名称"
                value={column.label || ''}
                onChange={(e) => updateColumn(index, { label: e.target.value })}
              />
              <button
                type="button"
                className="icon-btn danger-text"
                onClick={() => set({ columns: component.columns!.filter((_, i) => i !== index) })}
              >
                <Trash2 size={14} />
              </button>
            </div>
          ))}
        </div>
      )}
      {component.type === 'form' && (
        <div className="nested-editor">
          <div className="panel-head">
            <b>表单字段</b>
            <button
              type="button"
              className="outline"
              onClick={() => set({ fields: [...(component.fields || []), { key: '', label: '', type: 'text' }] })}
            >
              <Plus size={14} />
              添加字段
            </button>
          </div>
          {(component.fields || []).map((field, index) => (
            <div className="field-card" key={index}>
              <div className="inline-fields">
                <input
                  placeholder="字段 key"
                  value={field.key}
                  onChange={(e) => updateField(index, { key: e.target.value })}
                />
                <input
                  placeholder="字段名称"
                  value={field.label}
                  onChange={(e) => updateField(index, { label: e.target.value })}
                />
                <select
                  aria-label={`${field.label || field.key || `字段 ${index + 1}`} 类型`}
                  value={field.type}
                  onChange={(e) => {
                    const type = e.target.value as PageField['type'];
                    updateField(index, {
                      type,
                      decimalPlaces: type === 'money' ? field.decimalPlaces : undefined,
                      rangeMode: type === 'dateRange' ? field.rangeMode : undefined,
                      itemFields: type === 'repeatable' ? field.itemFields : undefined,
                      maxItems: type === 'repeatable' ? field.maxItems : undefined,
                      defaultValue: ['attachment', 'playerSelect', 'zoneSelect', 'itemSelect'].includes(type)
                        ? undefined
                        : field.defaultValue,
                      itemOptionsModule: type === 'itemSelect' ? field.itemOptionsModule : undefined,
                      remote:
                        type === 'select' || type === 'treeSelect'
                          ? field.remote
                          : type === 'password' || type === 'attachment' || !field.remote?.validation
                            ? undefined
                            : { validation: field.remote.validation },
                    });
                  }}
                >
                  <option value="text">文本</option>
                  <option value="number">数字</option>
                  <option value="integer">整数</option>
                  <option value="decimal">精确小数</option>
                  <option value="money">金额</option>
                  <option value="password">密码</option>
                  <option value="checkbox">勾选</option>
                  <option value="switch">开关</option>
                  <option value="date">日期</option>
                  <option value="datetime">日期时间</option>
                  <option value="dateRange">日期范围</option>
                  <option value="select">下拉</option>
                  <option value="treeSelect">树选择</option>
                  <option value="playerSelect">游戏角色选择</option>
                  <option value="zoneSelect">区服选择</option>
                  <option value="itemSelect">物品选择</option>
                  <option value="radio">单选组</option>
                  <option value="multiSelect">多选列表</option>
                  <option value="checkboxGroup">复选组</option>
                  <option value="repeatable">可重复明细</option>
                  {(component.dataSource?.type === 'command' || field.type === 'attachment') && (
                    <option value="attachment">文本附件</option>
                  )}
                  <option value="textarea">多行文本</option>
                </select>
                <button
                  type="button"
                  className="icon-btn danger-text"
                  aria-label={`移除字段 ${field.label || field.key || index + 1}`}
                  onClick={() => set({ fields: component.fields!.filter((_, i) => i !== index) })}
                >
                  <Trash2 size={14} />
                </button>
              </div>
              <label className="checkbox-label">
                <input
                  type="checkbox"
                  checked={Boolean(field.required)}
                  onChange={(e) => updateField(index, { required: e.target.checked })}
                />
                必填
              </label>
              {field.type === 'money' && (
                <label>
                  金额小数位
                  <input
                    aria-label={`${field.label || field.key || `字段 ${index + 1}`} 金额小数位`}
                    type="number"
                    min={0}
                    max={Number.MAX_SAFE_INTEGER}
                    step={1}
                    value={field.decimalPlaces ?? DEFAULT_MONEY_PLACES}
                    onChange={(event) =>
                      updateField(index, {
                        decimalPlaces: event.target.value === '' ? undefined : Number(event.target.value),
                      })
                    }
                  />
                </label>
              )}
              {field.type === 'dateRange' && (
                <label>
                  范围精度
                  <select
                    aria-label={`${field.label || field.key || `字段 ${index + 1}`} 范围精度`}
                    value={field.rangeMode ?? 'date'}
                    onChange={(event) => updateField(index, { rangeMode: event.target.value as DateRangeMode })}
                  >
                    <option value="date">日期</option>
                    <option value="datetime">日期时间</option>
                  </select>
                </label>
              )}
              {field.type === 'repeatable' && (
                <PageRepeatableEditor field={field} onChange={(patch) => updateField(index, patch)} />
              )}
              {field.type === 'itemSelect' && (
                <label>
                  物品目录读取模块
                  <input
                    aria-label={`${field.label || field.key} 物品目录读取模块`}
                    maxLength={200}
                    value={field.itemOptionsModule ?? ''}
                    onChange={(event) => updateField(index, { itemOptionsModule: event.target.value.trim() })}
                  />
                </label>
              )}
              {staticChoice(field.type) && !field.remote?.options && (
                <input
                  placeholder="选项，用逗号分隔"
                  value={(field.options || []).join(',')}
                  onChange={(e) =>
                    updateField(index, {
                      options: e.target.value
                        .split(',')
                        .map((x) => x.trim())
                        .filter(Boolean),
                    })
                  }
                />
              )}
              <PageFieldRulesEditor
                field={field}
                siblings={component.fields!}
                onChange={(patch) => updateField(index, patch)}
              />
              <PageFieldRemoteEditor
                field={field}
                fields={component.fields!}
                onChange={(remote) => updateField(index, { remote })}
              />
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

export function PageAdmin() {
  const [rows, setRows] = useState<PageDefinition[]>([]);
  const [editing, setEditing] = useState<PageDefinition | null>(null);
  const [historyId, setHistoryId] = useState<number>();
  const [form, setForm] = useState({ pageKey: '', moduleKey: '', name: '', route: '', configJson: starter });
  const schemaHistory = usePageSchemaHistory(starterSchema);
  const { schema } = schemaHistory;
  const [selected, setSelected] = useState<string>();
  const [advanced, setAdvanced] = useState(false);
  const [preview, setPreview] = useState(false);
  const [assetsOpen, setAssetsOpen] = useState(false);
  const [busy, setBusy] = useState(true);
  const listRequest = useRef(0);
  const { error: showError, success } = useNotice();
  const { user } = useAuth();
  const canRelease = !!user && hasPermission(user, 'config:release');
  const canWrite = !!user && hasPermission(user, 'config:write');
  const draft = useMemo(() => {
    try {
      const current = advanced ? parsePageSchema(form.configJson) : schema;
      return { schema: current, errors: validatePageSchema(current) };
    } catch {
      return { schema: null, errors: ['页面配置 JSON 无效'] };
    }
  }, [advanced, form.configJson, schema]);
  const { errors } = draft;
  const load = useCallback(() => {
    const request = ++listRequest.current;
    setBusy(true);
    listAdmin<PageDefinition>('pages')
      .then((result) => {
        if (request === listRequest.current) setRows(result);
      })
      .catch((e) => {
        if (request === listRequest.current) showError(e, '页面配置加载失败');
      })
      .finally(() => {
        if (request === listRequest.current) setBusy(false);
      });
  }, [showError]);
  useEffect(() => {
    load();
    return () => {
      listRequest.current += 1;
    };
  }, [load]);
  const release = usePageRelease(load);
  const values =
    draft.schema &&
    !errors.length &&
    [form.pageKey, form.moduleKey, form.name, form.route].every((value) => value.trim())
      ? { ...form, configJson: serializePageSchema(draft.schema) }
      : null;
  const persistence = usePageDraft(editing, values, !canWrite || busy || !!release.attempt, (saved, manual) => {
    setEditing(saved);
    setRows((current) =>
      current.some(({ id }) => id === saved.id)
        ? current.map((row) => (row.id === saved.id ? saved : row))
        : [...current, saved],
    );
    if (manual) success('页面草稿已保存');
  });
  const saving = persistence.state.status === 'saving';
  const needsSave =
    persistence.dirty ||
    (!values && (!!editing || [form.name, form.pageKey, form.moduleKey, form.route].some(Boolean)));
  useEffect(() => {
    if (!needsSave && !saving) return;
    function preserveDraft(event: BeforeUnloadEvent) {
      event.preventDefault();
      event.returnValue = '';
    }
    window.addEventListener('beforeunload', preserveDraft);
    return () => window.removeEventListener('beforeunload', preserveDraft);
  }, [needsSave, saving]);
  const historyPage = rows.find((row) => row.id === historyId);
  const applySchema = (next: PageSchema) => {
    schemaHistory.change(next);
  };
  const reset = (nextSchema = starterSchema) => {
    if (needsSave && !window.confirm('放弃当前尚未保存的页面编辑？')) return;
    persistence.start();
    setEditing(null);
    schemaHistory.reset(nextSchema);
    setSelected(undefined);
    setAdvanced(false);
    setPreview(false);
    setForm({ pageKey: '', moduleKey: '', name: '', route: '', configJson: serializePageSchema(nextSchema) });
  };
  const edit = (row: PageDefinition, reload = false) => {
    if (!reload && needsSave && !window.confirm('放弃当前尚未保存的页面编辑？')) return;
    try {
      const next = parsePageSchema(String(row.configJson || starter));
      const initial = {
        pageKey: row.pageKey,
        moduleKey: row.moduleKey,
        name: row.name,
        route: row.route,
        configJson: serializePageSchema(next),
      };
      persistence.start(initial);
      setEditing(row);
      setAdvanced(false);
      schemaHistory.reset(next);
      setSelected(undefined);
      setForm(initial);
    } catch {
      showError(new Error('页面 Schema 无效'), '无法编辑页面');
    }
  };
  const submit = (event: React.FormEvent) => {
    event.preventDefault();
    if (canWrite && !saving && !release.attempt) persistence.save();
  };
  async function reloadDraft() {
    if (!editing || !window.confirm('读取服务端草稿会替换当前编辑。继续读取？')) return;
    const request = ++listRequest.current;
    setBusy(true);
    try {
      const fresh = await listAdmin<PageDefinition>('pages');
      if (request !== listRequest.current) return;
      setRows(fresh);
      const saved = fresh.find(({ id }) => id === editing.id);
      if (saved) edit(saved, true);
      else showError(new Error('服务端草稿已不存在'));
    } catch (error) {
      showError(error, '读取服务端草稿失败');
    } finally {
      if (request === listRequest.current) setBusy(false);
    }
  }
  function useAsset({ asset, revision, content, copy, target }: PageAssetApplication) {
    if (saving || advanced) return;
    if (
      (asset.kind === 'PAGE' || target) &&
      !window.confirm(`应用「${asset.name}」版本 ${revision}，替换当前${target ? '组件' : '页面'}草稿内容？`)
    )
      return;
    try {
      applySchema(applyPageAsset(schema, content, asset.kind, copy ? undefined : { id: asset.id, revision }, target));
      setSelected(target);
      setAssetsOpen(false);
    } catch (error) {
      showError(error, '无法应用模板版本');
    }
  }
  const selectedComponent =
    componentEntries(schema.components).find(({ component }) => component.id === selected)?.component ??
    schema.components[0];
  return (
    <>
      <div className="page-title">
        <div>
          <h1>页面配置</h1>
          <p>拖拽组件、填写属性即可搭建页面；复杂场景仍可切换高级 JSON。</p>
        </div>
        <div className="toolbar">
          {canWrite && (
            <select
              aria-label="页面模板"
              disabled={saving || busy}
              defaultValue=""
              onChange={(e) => e.target.value && reset(templates[e.target.value].schema)}
            >
              <option value="">使用模板</option>
              {Object.entries(templates).map(([key, item]) => (
                <option key={key} value={key}>
                  {item.label}
                </option>
              ))}
            </select>
          )}
          {canWrite && (
            <button className="primary" disabled={saving || busy} onClick={() => reset()}>
              <Plus size={17} />
              新建页面
            </button>
          )}
          {canWrite && (
            <button
              type="button"
              className="outline"
              disabled={advanced || saving}
              onClick={() => setAssetsOpen((open) => !open)}
            >
              <BookOpen size={15} /> 模板库
            </button>
          )}
        </div>
      </div>
      {canWrite && assetsOpen && !advanced && (
        <PageAssetLibrary
          schema={schema}
          selected={selectedComponent}
          onApply={useAsset}
          onClose={() => setAssetsOpen(false)}
        />
      )}
      {canWrite && (
        <form className="page-builder" onSubmit={submit}>
          <div className="panel config-form page-meta">
            <h3>{editing ? '编辑页面' : '创建页面'}</h3>
            <div className="inline-fields">
              <label>
                页面标识
                <input
                  required
                  value={form.pageKey}
                  onChange={(e) => setForm({ ...form, pageKey: e.target.value })}
                  placeholder="player-overview"
                />
              </label>
              <label>
                页面名称
                <input
                  required
                  value={form.name}
                  onChange={(e) => setForm({ ...form, name: e.target.value })}
                  placeholder="玩家概览"
                />
              </label>
            </div>
            <div className="inline-fields">
              <label>
                模块标识
                <input
                  required
                  value={form.moduleKey}
                  onChange={(e) => setForm({ ...form, moduleKey: e.target.value })}
                  placeholder="players"
                />
              </label>
              <label>
                访问路由
                <input
                  required
                  value={form.route}
                  onChange={(e) => setForm({ ...form, route: e.target.value })}
                  placeholder="/custom/players"
                />
              </label>
            </div>
            {!advanced && (
              <>
                <label>
                  页面说明
                  <input
                    value={schema.description || ''}
                    onChange={(e) => applySchema({ ...schema, description: e.target.value })}
                  />
                </label>
                <div className="inline-fields">
                  <label>
                    桌面列数
                    <input
                      type="number"
                      min="1"
                      max="24"
                      value={schema.layout.columns}
                      onChange={(e) =>
                        applySchema({ ...schema, layout: { ...schema.layout, columns: Number(e.target.value) || 12 } })
                      }
                    />
                  </label>
                  <label>
                    平板列数
                    <input
                      type="number"
                      min="1"
                      max="24"
                      value={schema.layout.tabletColumns || schema.layout.columns}
                      onChange={(e) =>
                        applySchema({
                          ...schema,
                          layout: { ...schema.layout, tabletColumns: Number(e.target.value) || schema.layout.columns },
                        })
                      }
                    />
                  </label>
                  <label>
                    移动列数
                    <input
                      type="number"
                      min="1"
                      max="24"
                      value={schema.layout.mobileColumns || 4}
                      onChange={(e) =>
                        applySchema({
                          ...schema,
                          layout: { ...schema.layout, mobileColumns: Number(e.target.value) || 4 },
                        })
                      }
                    />
                  </label>
                  <label>
                    栅格间距
                    <input
                      type="number"
                      min="0"
                      max="64"
                      value={schema.layout.gap || 16}
                      onChange={(e) =>
                        applySchema({ ...schema, layout: { ...schema.layout, gap: Number(e.target.value) || 16 } })
                      }
                    />
                  </label>
                </div>
              </>
            )}
            <div className="builder-tabs">
              <button
                type="button"
                className={!advanced ? 'active' : ''}
                disabled={advanced && !draft.schema}
                onClick={() => {
                  if (advanced && draft.schema) applySchema(draft.schema);
                  setAdvanced(false);
                }}
              >
                可视化编辑
              </button>
              <button
                type="button"
                className={advanced ? 'active' : ''}
                onClick={() => {
                  if (!advanced) setForm((current) => ({ ...current, configJson: serializePageSchema(schema) }));
                  setAdvanced(true);
                }}
              >
                高级 JSON
              </button>
              <button type="button" className="outline" onClick={() => setPreview((x) => !x)}>
                <Eye size={15} />
                {preview ? '关闭预览' : '实时预览'}
              </button>
            </div>
            {advanced ? (
              <textarea
                aria-label="页面配置 JSON"
                rows={18}
                value={form.configJson}
                onChange={(e) => setForm({ ...form, configJson: e.target.value })}
              />
            ) : (
              <div className="builder-grid">
                <PageBuilderCanvas
                  schema={schema}
                  selected={selectedComponent?.id}
                  onSelect={setSelected}
                  onChange={applySchema}
                  undo={schemaHistory.undo}
                  redo={schemaHistory.redo}
                  canUndo={schemaHistory.canUndo}
                  canRedo={schemaHistory.canRedo}
                />
                <aside className="component-properties">
                  <b>组件属性</b>
                  {selectedComponent ? (
                    <ComponentEditor
                      component={selectedComponent}
                      components={componentEntries(schema.components).map(({ component }) => component)}
                      linkPages={rows.filter(
                        (page) =>
                          page.enabled && page.published && page.id !== editing?.id && isCustomPageRoute(page.route),
                      )}
                      onChange={(next) =>
                        applySchema({
                          ...schema,
                          components: updateComponent(schema.components, selectedComponent.id, next),
                        })
                      }
                    />
                  ) : (
                    <p className="muted">请选择画布中的组件</p>
                  )}
                </aside>
              </div>
            )}
            {errors.length > 0 && (
              <div className="validation-errors">
                <b>保存前需要修正：</b>
                {errors.map((error) => (
                  <div key={error}>{error}</div>
                ))}
              </div>
            )}
            <div className="op-actions">
              <button
                className="primary"
                disabled={
                  busy ||
                  saving ||
                  !!release.attempt ||
                  !values ||
                  persistence.state.status === 'conflict' ||
                  (!!editing && !needsSave)
                }
              >
                <Save size={16} />
                保存草稿
              </button>
              {editing && (saving || persistence.state.status === 'saved') && (
                <span role="status">{saving ? '正在保存草稿…' : needsSave ? '有待保存的更改' : '草稿已保存'}</span>
              )}
            </div>
            {persistence.state.message && (
              <div className="validation-errors" role="alert">
                <span>{persistence.state.message}</span>
                {persistence.state.status === 'conflict' && (
                  <button type="button" className="outline" disabled={busy} onClick={() => void reloadDraft()}>
                    读取服务端草稿
                  </button>
                )}
              </div>
            )}
          </div>
        </form>
      )}
      {canWrite && preview && draft.schema && !errors.length && (
        <div className="panel page-preview">
          <div className="panel-head">
            <h3>实时预览</h3>
            <span>预览不会触发远程操作</span>
          </div>
          <DynamicPageRenderer
            page={{
              name: form.name || '页面预览',
              moduleKey: form.moduleKey,
              configJson: serializePageSchema(draft.schema),
            }}
            preview
          />
        </div>
      )}
      <div className="panel table-panel">
        <div className="panel-head">
          <h3>已配置页面</h3>
          <span>{busy ? '加载中…' : `${rows.length} 条`}</span>
        </div>
        {release.message && <p role="status">{release.message}</p>}
        {release.attempt && (
          <div className="toolbar">
            <span role="status">
              {release.attempt.page.name} · {release.attempt.revision === undefined ? '发布' : '回滚'}
              {release.running ? '处理中' : '状态待确认'}
              {release.attempt.commandId !== undefined && ` #${release.attempt.commandId}`}
            </span>
            {!release.running && (
              <button type="button" className="outline" onClick={release.resume}>
                继续查询状态
              </button>
            )}
          </div>
        )}
        {!busy && !rows.length ? (
          <div className="empty-state">
            <p>还没有页面配置。</p>
            <span className="muted">可以从模板开始，或添加第一个组件。</span>
          </div>
        ) : (
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>页面</th>
                  <th>路由</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={row.id}>
                    <td>{row.name}</td>
                    <td>{row.route}</td>
                    <td>
                      <span className={'badge ' + (row.published ? 'success' : 'neutral')}>
                        {row.published ? '已发布' : '草稿'} · {row.enabled ? '启用' : '停用'}
                      </span>
                      {row.published && row.draftRevision !== row.activeRevision && (
                        <span className="badge neutral">待发布草稿</span>
                      )}
                    </td>
                    <td>
                      {canWrite && (
                        <button type="button" className="outline" disabled={saving || busy} onClick={() => edit(row)}>
                          编辑
                        </button>
                      )}
                      <button type="button" className="outline" onClick={() => setHistoryId(row.id)}>
                        <History size={14} /> 版本历史
                      </button>
                      {canRelease && (
                        <button
                          type="button"
                          className="outline"
                          onClick={() => release.start(row)}
                          disabled={
                            !!release.attempt ||
                            saving ||
                            busy ||
                            (editing?.id === row.id && needsSave) ||
                            (row.published && !!row.activeRevision && row.draftRevision === row.activeRevision)
                          }
                        >
                          <Upload size={14} />
                          发布
                        </button>
                      )}
                      {canWrite && (
                        <button
                          type="button"
                          className="outline"
                          disabled={
                            release.attempt?.page.id === row.id || (editing?.id === row.id && (saving || needsSave))
                          }
                          onClick={() =>
                            toggleAdmin('pages', row.id, !row.enabled)
                              .then(() => {
                                success('页面状态已更新');
                                load();
                              })
                              .catch((e) => showError(e, '状态更新失败'))
                          }
                        >
                          <Power size={14} />
                          {row.enabled ? '停用' : '启用'}
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
      {historyPage && (
        <PageReleaseHistory
          key={`${historyPage.id}:${historyPage.version}`}
          page={historyPage}
          pending={!!release.attempt || saving || busy || (editing?.id === historyPage.id && needsSave)}
          canRelease={canRelease}
          onClose={() => setHistoryId(undefined)}
          onRollback={(revision) => release.start(historyPage, revision)}
        />
      )}
    </>
  );
}
