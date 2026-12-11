import { MAX_PAGE_COMPONENTS, MAX_PAGE_CONFIG_LENGTH, MAX_PAGE_DEPTH } from './pageTree';
import { formRuleError } from './pageFormRules';
import { pageOutputBindingsError } from './pageOutputBindings';
import { outlineDefaults, outlineKeys, type PageOutlineConfig } from './pageOutline';
import type { DateRangeMode } from './pageDateRanges';

export type ComponentType =
  | 'text'
  | 'stats'
  | 'table'
  | 'chart'
  | 'record'
  | 'outline'
  | 'form'
  | 'button'
  | 'container';
export type PageChartConfig = { mode: 'bar' | 'line' | 'pie'; group: string; metric: string };
export const PAGE_RECORD_LABELS = { details: '详情列表', status: '状态标签', progress: '任务进度' } as const;
export type PageRecordMode = keyof typeof PAGE_RECORD_LABELS;
export type PageContainerMode = 'grid' | 'cards' | 'split' | 'tabs' | 'accordion' | 'steps' | 'dialog' | 'drawer';
export const PAGE_CONTAINER_LABELS: Record<PageContainerMode, string> = {
  grid: '响应式栅格',
  cards: '卡片布局',
  split: '双栏布局',
  tabs: '标签页',
  accordion: '折叠面板',
  steps: '步骤',
  dialog: '弹窗',
  drawer: '抽屉',
};
export const PAGE_SPLIT_WIDTHS = { equal: '等宽', 'left-wide': '左宽右窄', 'right-wide': '左窄右宽' } as const;
export type PageSplitWidth = keyof typeof PAGE_SPLIT_WIDTHS;

export type FieldType =
  | 'text'
  | 'number'
  | 'integer'
  | 'decimal'
  | 'money'
  | 'password'
  | 'checkbox'
  | 'switch'
  | 'date'
  | 'datetime'
  | 'dateRange'
  | 'select'
  | 'treeSelect'
  | 'playerSelect'
  | 'zoneSelect'
  | 'itemSelect'
  | 'radio'
  | 'multiSelect'
  | 'checkboxGroup'
  | 'repeatable'
  | 'attachment'
  | 'textarea';
export type PageLookup = { moduleKey: string; parameter: string };
export type PageFieldRemote = {
  options?: PageLookup & {
    path: string;
    valueField: string;
    labelField: string;
    fromField?: string;
    parentField?: string;
  };
  validation?: PageLookup & { path: string };
};

export type ParamBinding = {
  /** Where a runtime parameter value comes from. */
  source: 'static' | 'scope' | 'url' | 'field' | 'output';
  /** Scope name, URL parameter, form field, or selected table output key. */
  key?: string;
  /** The producing table for an output binding. */
  componentId?: string;
  /** Static fallback/value when the source resolves to nothing. */
  value?: unknown;
};

export type PageQueryFilterBinding = {
  source: 'static' | 'scope' | 'url' | 'input' | 'output';
  key?: string;
  componentId?: string;
  value?: unknown;
};

export type Condition = {
  field?: string;
  op: 'eq' | 'ne' | 'in' | 'notIn' | 'empty' | 'notEmpty';
  value?: unknown;
};

export type PageColumn = {
  key: string;
  label: string;
  sortable?: boolean;
  filterable?: boolean;
  align?: 'left' | 'center' | 'right';
  format?: 'text' | 'number' | 'datetime' | 'boolean' | 'badge';
  badgeMap?: Record<string, 'success' | 'danger' | 'warning' | 'neutral'>;
};

export type PageField = {
  key: string;
  label: string;
  type: FieldType;
  required?: boolean;
  placeholder?: string;
  help?: string;
  options?: string[];
  decimalPlaces?: number;
  rangeMode?: DateRangeMode;
  itemFields?: PageField[];
  maxItems?: number;
  itemOptionsModule?: string;
  defaultValue?: unknown;
  visibleWhen?: Condition;
  disabledWhen?: Condition;
  requiredWhen?: Condition;
  remote?: PageFieldRemote;
};

export type DataSourceRef = {
  type: 'module' | 'datasource' | 'query' | 'command' | 'page';
  moduleKey?: string;
  id?: number;
  version?: number;
  queryName?: string;
  commandKey?: string;
  commandName?: string;
  pageRoute?: string;
  /** Per-component request parameter bindings, resolved at runtime. */
  params?: Record<string, ParamBinding>;
  formInputMode?: 'bindings';
  queryFilters?: Record<string, PageQueryFilterBinding>;
};

export type ComponentLayout = {
  span?: number;
  tabletSpan?: number;
  mobileSpan?: number;
};
export type PageAssetReference = { id: number; revision: number };
export type PageAssetInput = { componentId: string; field: string; label: string };

export type PageComponent = {
  id: string;
  type: ComponentType;
  title?: string;
  /** Stable name used by saved fragments and cross-component references. */
  name?: string;
  content?: string;
  dataPath?: string;
  dataSource?: DataSourceRef;
  columns?: PageColumn[];
  chart?: PageChartConfig;
  recordMode?: PageRecordMode;
  outline?: PageOutlineConfig;
  fields?: PageField[];
  parameters?: Record<string, unknown>;
  layout?: ComponentLayout;
  /** Data/display capabilities enabled per component. */
  refreshable?: boolean;
  pagination?: boolean;
  pageSize?: number;
  sortable?: boolean;
  filterable?: boolean;
  exportable?: boolean;
  emptyText?: string;
  visibleWhen?: Condition;
  permissions?: string[];
  children?: PageComponent[];
  childLayout?: PageLayout;
  containerMode?: PageContainerMode;
  splitWidth?: PageSplitWidth;
  sourceAsset?: PageAssetReference;
  outputColumns?: string[];
  outputSelection?: 'multiple';
};

export type PageLayout = {
  columns: number;
  tabletColumns?: number;
  mobileColumns?: number;
  gap?: number;
};

export type PageSchema = {
  version: 1;
  description?: string;
  layout: PageLayout;
  components: PageComponent[];
  sourceAsset?: PageAssetReference;
  assetInputs?: PageAssetInput[];
};

export const COMPONENT_LABELS: Record<ComponentType, string> = {
  text: '说明文本',
  stats: '统计卡片',
  table: '数据表格',
  chart: '查询图表',
  record: '查询记录',
  outline: '查询时间线和树',
  form: '操作表单',
  button: '操作按钮',
  container: '容器',
};

export type ComponentDefinition = {
  type: ComponentType;
  label: string;
  icon: string;
  description: string;
  requiresDataSource: boolean;
  defaults: (index: number) => Partial<PageComponent>;
};

/**
 * Single source of truth for component metadata. Both the page editor and the
 * runtime renderer derive their behaviour from this registry, so adding a new
 * component no longer means editing several hard-coded switch branches.
 */
export const COMPONENT_REGISTRY: Record<ComponentType, ComponentDefinition> = {
  text: {
    type: 'text',
    label: '说明文本',
    icon: 'align-left',
    description: '展示静态说明、公告或操作指引',
    requiresDataSource: false,
    defaults: (index) => ({
      id: `text-${Date.now()}-${index}`,
      type: 'text',
      title: '说明文本',
      content: '请输入页面说明',
      layout: { span: 12, mobileSpan: 12 },
    }),
  },
  stats: {
    type: 'stats',
    label: '统计卡片',
    icon: 'gauge',
    description: '把数据中的数值渲染为指标卡片',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `stats-${Date.now()}-${index}`,
      type: 'stats',
      title: '统计卡片',
      layout: { span: 6, tabletSpan: 6, mobileSpan: 12 },
    }),
  },
  table: {
    type: 'table',
    label: '数据表格',
    icon: 'table',
    description: '展示列表数据，支持分页、排序和筛选',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `table-${Date.now()}-${index}`,
      type: 'table',
      title: '数据表格',
      columns: [{ key: 'id', label: 'ID' }],
      layout: { span: 12, tabletSpan: 12, mobileSpan: 12 },
      pagination: true,
      pageSize: 20,
      refreshable: true,
      filterable: true,
      emptyText: '暂无数据',
    }),
  },
  chart: {
    type: 'chart',
    label: '查询图表',
    icon: 'chart-column',
    description: '将聚合查询显示为柱状、折线或饼图',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `chart-${Date.now()}-${index}`,
      type: 'chart',
      title: '查询图表',
      dataSource: { type: 'query' },
      layout: { span: 12, tabletSpan: 12, mobileSpan: 12 },
      refreshable: true,
    }),
  },
  record: {
    type: 'record',
    label: COMPONENT_LABELS.record,
    icon: 'list',
    description: '将单条查询记录显示为详情、状态或进度',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `record-${Date.now()}-${index}`,
      type: 'record',
      title: '记录详情',
      recordMode: 'details',
      columns: [],
      refreshable: true,
      layout: { span: 12 },
    }),
  },
  outline: {
    type: 'outline',
    label: COMPONENT_LABELS.outline,
    icon: 'list-tree',
    description: '用查询字段组织时间线或父子树',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `outline-${Date.now()}-${index}`,
      type: 'outline',
      title: '查询时间线和树',
      dataSource: { type: 'query' },
      outline: outlineDefaults('timeline', []),
      columns: [],
      refreshable: true,
      layout: { span: 12 },
    }),
  },
  form: {
    type: 'form',
    label: '操作表单',
    icon: 'form-input',
    description: '收集输入并提交到模块操作',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `form-${Date.now()}-${index}`,
      type: 'form',
      title: '操作表单',
      fields: [{ key: 'playerId', label: '玩家 ID', type: 'text', required: true }],
      layout: { span: 12, tabletSpan: 12, mobileSpan: 12 },
    }),
  },
  button: {
    type: 'button',
    label: '操作按钮',
    icon: 'mouse-pointer-click',
    description: '一键执行模块操作',
    requiresDataSource: true,
    defaults: (index) => ({
      id: `button-${Date.now()}-${index}`,
      type: 'button',
      title: '执行操作',
      parameters: {},
      layout: { span: 3, tabletSpan: 3, mobileSpan: 6 },
    }),
  },
  container: {
    type: 'container',
    label: '容器',
    icon: 'layout-grid',
    description: '将组件组织到独立的响应式栅格',
    requiresDataSource: false,
    defaults: (index) => ({
      id: `container-${Date.now()}-${index}`,
      type: 'container',
      title: '容器',
      layout: { span: 12 },
      childLayout: { columns: 12, tabletColumns: 8, mobileColumns: 4, gap: 12 },
      children: [],
    }),
  },
};

export const createComponent = (type: ComponentType, index = 0): PageComponent => {
  const definition = COMPONENT_REGISTRY[type];
  return { ...definition.defaults(index) } as PageComponent;
};

export const templates: Record<string, { label: string; schema: PageSchema }> = {
  player: {
    label: '玩家详情模板',
    schema: {
      version: 1,
      description: '查看玩家核心信息',
      layout: { columns: 12, tabletColumns: 12, mobileColumns: 4, gap: 16 },
      components: [
        {
          ...createComponent('stats', 0),
          id: 'player-stats',
          title: '玩家概览',
          dataSource: { type: 'module', moduleKey: 'players' },
        },
        {
          ...createComponent('table', 1),
          id: 'player-events',
          title: '玩家记录',
          dataSource: { type: 'module', moduleKey: 'players' },
          dataPath: 'items',
        },
      ],
    },
  },
  mail: {
    label: '邮件发送模板',
    schema: {
      version: 1,
      description: '向指定玩家发送运营邮件',
      layout: { columns: 12, tabletColumns: 12, mobileColumns: 4, gap: 16 },
      components: [
        {
          ...createComponent('form', 0),
          id: 'mail-form',
          title: '发送邮件',
          dataSource: { type: 'module', moduleKey: 'mails' },
          fields: [
            { key: 'playerId', label: '玩家 ID', type: 'text', required: true },
            { key: 'title', label: '邮件标题', type: 'text', required: true },
            { key: 'content', label: '邮件内容', type: 'textarea', required: true },
          ],
        },
      ],
    },
  },
  dashboard: {
    label: '数据看板模板',
    schema: {
      version: 1,
      description: '运营数据概览',
      layout: { columns: 12, tabletColumns: 12, mobileColumns: 4, gap: 16 },
      components: [
        {
          ...createComponent('stats', 0),
          id: 'overview-stats',
          title: '核心指标',
          dataSource: { type: 'module', moduleKey: 'overview' },
        },
        {
          ...createComponent('table', 1),
          id: 'overview-table',
          title: '最新数据',
          dataSource: { type: 'module', moduleKey: 'overview' },
        },
      ],
    },
  },
};

const spanErrors = (span: number | undefined, max: number, path: string, errors: string[]) => {
  if (span != null && (span < 1 || span > max)) errors.push(`${path} 超出栅格范围`);
};

export function canExportPageQuery(component: PageComponent) {
  const source = component.dataSource;
  return (
    component.type === 'table' &&
    source?.type === 'query' &&
    Number.isSafeInteger(source.id) &&
    (source.id ?? 0) > 0 &&
    Number.isSafeInteger(source.version) &&
    (source.version ?? -1) >= 0 &&
    !Object.keys(source.queryFilters ?? {}).length &&
    !component.dataPath
  );
}

export function isCustomPageRoute(route: unknown): route is string {
  return typeof route === 'string' && route.length <= 500 && /^\/custom(?:\/[a-zA-Z0-9_-]+)+$/.test(route);
}

export function validatePageSchema(schema: PageSchema): string[] {
  const errors: string[] = [];
  if (serializePageSchema(schema).length > MAX_PAGE_CONFIG_LENGTH)
    errors.push('页面配置超过 8000 字符，请减少组件内容');
  if (schema.version !== 1) errors.push('version 必须为 1');
  if (!schema.layout || schema.layout.columns < 1 || schema.layout.columns > 24)
    errors.push('layout.columns 必须在 1 到 24 之间');
  const tablet = schema.layout?.tabletColumns ?? schema.layout?.columns ?? 12;
  const mobile = schema.layout?.mobileColumns ?? tablet;
  if (tablet < 1 || tablet > 24) errors.push('layout.tabletColumns 必须在 1 到 24 之间');
  if (mobile < 1 || mobile > 24) errors.push('layout.mobileColumns 必须在 1 到 24 之间');
  if (!Array.isArray(schema.components) || schema.components.length === 0) errors.push('至少添加一个组件');
  const ids = new Set<string>();
  function validateComponent(component: PageComponent, path: string, depth: number) {
    if (depth > MAX_PAGE_DEPTH) {
      errors.push(`${path} 超出组件嵌套深度`);
      return;
    }
    if (!component.id?.trim()) errors.push(`${path}.id 不能为空`);
    if (ids.has(component.id)) {
      errors.push(`${path}.id 不能重复`);
      return;
    }
    ids.add(component.id);
    if (!COMPONENT_REGISTRY[component.type]) errors.push(`${path}.type 不支持`);
    spanErrors(component.layout?.span, schema.layout.columns, `${path}.layout.span`, errors);
    spanErrors(component.layout?.tabletSpan, tablet, `${path}.layout.tabletSpan`, errors);
    spanErrors(component.layout?.mobileSpan, mobile, `${path}.layout.mobileSpan`, errors);
    const definition = COMPONENT_REGISTRY[component.type];
    if (definition?.requiresDataSource && !component.dataSource) errors.push(`${path}.dataSource 不能为空`);
    if (component.exportable && !canExportPageQuery(component))
      errors.push(`${path} 的导出需要直接绑定保存查询，页面参数或结果路径需先取消导出设置`);
    if (
      component.dataSource?.type === 'page' &&
      (component.type !== 'button' ||
        !isCustomPageRoute(component.dataSource.pageRoute) ||
        component.dataSource.params !== undefined)
    )
      errors.push(`${path} 的跳转需要选择自定义页面`);
    if (component.dataSource?.type === 'query') {
      const { id, version } = component.dataSource;
      if (!Number.isSafeInteger(id) || (id ?? 0) < 1 || !Number.isSafeInteger(version) || (version ?? -1) < 0)
        errors.push(`${path} 需要选择保存的查询`);
      if (
        !component.columns?.length ||
        component.columns.length > 30 ||
        component.columns.some(({ key, label }) => !key || !label)
      )
        errors.push(`${path} 需要选择 1 到 30 个查询字段`);
      const filters = component.dataSource.queryFilters;
      if (
        filters &&
        (Object.keys(filters).length > 10 ||
          Object.entries(filters).some(
            ([key, binding]) =>
              !key.trim() ||
              !binding ||
              (binding.source === 'static'
                ? !['string', 'number', 'boolean'].includes(typeof binding.value) || binding.value === ''
                : binding.source === 'url'
                  ? !binding.key?.trim()
                  : binding.source === 'scope'
                    ? !['gameId', 'environmentId'].includes(binding.key ?? '')
                    : binding.source === 'output'
                      ? !binding.componentId?.trim() || !binding.key?.trim()
                      : binding.source !== 'input'),
          ))
      )
        errors.push(`${path} 的页面查询参数配置无效`);
    }
    if (
      component.dataSource?.type === 'command' &&
      (!component.dataSource.commandKey ||
        !Number.isSafeInteger(component.dataSource.version) ||
        (component.dataSource.version ?? -1) < 0)
    ) {
      errors.push(`${path} 需要选择已发布命令`);
    }
    if (
      component.type === 'table' &&
      (!component.columns?.length || component.columns.some((column) => !column.key || !column.label))
    )
      errors.push(`${path}.columns 必须包含 key 和 label`);
    if (component.type === 'chart') {
      const chart = component.chart;
      const selected = component.columns?.map(({ key }) => key);
      if (
        component.dataSource?.type !== 'query' ||
        !chart ||
        !['bar', 'line', 'pie'].includes(chart.mode) ||
        selected?.length !== 2 ||
        chart.group === chart.metric ||
        !selected.includes(chart.group) ||
        !selected.includes(chart.metric)
      )
        errors.push(`${path} 的图表需要分组和指标`);
    }
    if (
      component.type === 'record' &&
      (component.dataSource?.type !== 'query' ||
        !Object.prototype.hasOwnProperty.call(PAGE_RECORD_LABELS, component.recordMode ?? '') ||
        (component.recordMode !== 'details' && component.columns?.length !== 1))
    )
      errors.push(`${path} 的记录展示需要保存的查询，状态和进度只可选择一个字段`);
    if (component.type === 'outline') {
      const config = component.outline;
      const selected = component.columns?.map(({ key }) => key) ?? [];
      const distinct =
        config?.mode === 'tree'
          ? config.id !== config.parent
          : config?.mode === 'timeline' && config.label !== config.time;
      const keys = config && outlineKeys(config);
      if (
        component.dataSource?.type !== 'query' ||
        !distinct ||
        !keys ||
        keys.size !== selected.length ||
        selected.some((key) => !keys.has(key)) ||
        new Set(selected).size !== selected.length
      )
        errors.push(`${path} 的时间线或树需要有效的查询字段映射`);
    }
    if (
      component.type === 'form' &&
      (!component.fields?.length || component.fields.some((field) => !field.key || !field.label || !field.type))
    )
      errors.push(`${path}.fields 定义不完整`);
    const error = formRuleError(
      component.type === 'form' ? (component.fields ?? []) : [],
      component.dataSource?.params,
    );
    if (error) errors.push(`${path} ${error}`);
    if (
      (component.fields ?? []).some(({ type }) => type === 'attachment') &&
      (component.type !== 'form' || component.dataSource?.type !== 'command')
    )
      errors.push(`${path} 的文本附件需要绑定命令表单`);
    if (component.type === 'container') {
      if (component.dataSource || !Array.isArray(component.children)) errors.push(`${path} 的容器配置无效`);
      if (
        component.containerMode &&
        !Object.prototype.hasOwnProperty.call(PAGE_CONTAINER_LABELS, component.containerMode)
      )
        errors.push(`${path} 的容器展示方式无效`);
      if (
        component.splitWidth !== undefined &&
        (component.containerMode !== 'split' ||
          !Object.prototype.hasOwnProperty.call(PAGE_SPLIT_WIDTHS, component.splitWidth))
      )
        errors.push(`${path} 的分栏比例无效`);
      const childLayout = component.childLayout;
      if (
        childLayout &&
        [childLayout.columns, childLayout.tabletColumns, childLayout.mobileColumns].some(
          (count) => count !== undefined && (!Number.isInteger(count) || count < 1 || count > 24),
        )
      )
        errors.push(`${path} 的容器列数必须在 1 到 24 之间`);
      if (Array.isArray(component.children))
        component.children.forEach((child, index) => validateComponent(child, `${path}.children[${index}]`, depth + 1));
    } else if (
      component.children !== undefined ||
      component.containerMode !== undefined ||
      component.splitWidth !== undefined
    ) {
      errors.push(`${path} 只有容器可以包含子组件`);
    }
  }
  schema.components?.forEach((component, index) => validateComponent(component, `components[${index}]`, 1));
  if (ids.size > MAX_PAGE_COMPONENTS) errors.push(`页面最多包含 ${MAX_PAGE_COMPONENTS} 个组件`);
  if (!errors.length) {
    const outputError = pageOutputBindingsError(schema.components);
    if (outputError) errors.push(outputError);
  }
  return errors;
}

export const serializePageSchema = (schema: PageSchema) => JSON.stringify(schema, null, 2);

/** Normalize a parsed schema so older stored configs keep rendering correctly. */
export function parsePageSchema(value: string): PageSchema {
  const parsed = JSON.parse(value) as PageSchema;
  if (!parsed || typeof parsed !== 'object' || parsed.version !== 1 || !Array.isArray(parsed.components)) {
    throw new Error('页面配置格式无效');
  }
  function normalize(component: PageComponent, depth: number): PageComponent {
    if (depth > MAX_PAGE_DEPTH || !component || typeof component !== 'object') throw new Error('页面组件结构无效');
    const { children } = component;
    if (children !== undefined && (component.type !== 'container' || !Array.isArray(children)))
      throw new Error('页面组件结构无效');
    return {
      ...component,
      dataSource: component.dataSource && { ...component.dataSource, type: component.dataSource.type ?? 'module' },
      layout: { span: 12, mobileSpan: 12, ...(component.layout || {}) },
      ...(component.type === 'container' && { children: (children ?? []).map((child) => normalize(child, depth + 1)) }),
    };
  }
  return {
    ...parsed,
    layout: parsed.layout && typeof parsed.layout === 'object' ? parsed.layout : { columns: 12, gap: 16 },
    components: parsed.components.map((component) => normalize(component, 1)),
  };
}
