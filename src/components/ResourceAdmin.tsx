import { useEffect, useState } from 'react';
import { Plus, Save, Trash2, Upload, Power, Plug } from 'lucide-react';
import { apiClient } from '../apiClient';
import { deleteAdmin, listAdmin, publishAdmin, saveAdmin, testConnection, toggleAdmin } from '../adminApi';
import { Permission } from './Permission';
import { useNotice } from '../notifications';
import type { AdminResource } from '../adminApi';

type FieldSpec = {
  key: string;
  label: string;
  type?: 'text' | 'textarea' | 'select' | 'number' | 'password' | 'checkbox' | 'reference';
  options?: string[];
  optionLabels?: Record<string, string>;
  reference?: AdminResource;
  required?: boolean;
  placeholder?: string;
  help?: string;
};
type ColumnSpec = {
  key: string;
  label: string;
  badge?: 'success' | 'neutral';
  flag?: 'enabled' | 'published' | 'secretConfigured';
};
type ResourceSpec = {
  title: string;
  description: string;
  fields: FieldSpec[];
  columns: ColumnSpec[];
  actions?: { test?: boolean; publish?: boolean };
  defaults: Record<string, unknown>;
  secretValue?: boolean;
};

const SPECS: Record<
  'integrations' | 'secrets' | 'data-sources' | 'sdk-integrations' | 'api-definitions' | 'parameters' | 'bindings',
  ResourceSpec
> = {
  integrations: {
    title: '接入管理',
    description: '配置远程服务地址、鉴权方式和关联密钥',
    fields: [
      { key: 'name', label: '连接名称', required: true },
      { key: 'baseUrl', label: '远程地址', required: true, placeholder: 'https://game-api.example.com' },
      { key: 'authType', label: '鉴权方式', type: 'select', options: ['NONE', 'API_KEY', 'BEARER'] },
      { key: 'authHeader', label: 'API Key Header', placeholder: 'X-API-Key', help: '鉴权方式为 API_KEY 时生效' },
      {
        key: 'secretReferenceId',
        label: '密钥引用',
        type: 'reference',
        reference: 'secrets',
        help: '鉴权方式非 NONE 时必填',
      },
      { key: 'description', label: '描述', type: 'textarea' },
    ],
    columns: [
      { key: 'name', label: '名称' },
      { key: 'baseUrl', label: '远程地址' },
      { key: 'authType', label: '鉴权' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    actions: { test: true },
    defaults: {
      name: '',
      baseUrl: '',
      authType: 'NONE',
      authHeader: 'X-API-Key',
      secretReferenceId: '',
      description: '',
    },
  },
  secrets: {
    title: '密钥管理',
    description: '配置远程鉴权密钥，列表仅返回是否已配置，不回显密钥原文',
    fields: [
      { key: 'name', label: '密钥名称', required: true },
      { key: 'provider', label: '提供方', type: 'select', options: ['ENV'] },
      { key: 'secretKey', label: '密钥值', type: 'password', help: '编辑时留空表示不修改' },
      { key: 'description', label: '描述', type: 'textarea' },
    ],
    columns: [
      { key: 'name', label: '名称' },
      { key: 'provider', label: '提供方' },
      { key: 'secretConfigured', label: '已配置', flag: 'secretConfigured' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    defaults: { name: '', provider: 'ENV', secretKey: '', description: '' },
    secretValue: true,
  },
  'data-sources': {
    title: '数据源管理',
    description: '按类型配置 API 或只读数据库；未安装连接器的类型会明确提示并由服务端拒绝执行',
    fields: [
      { key: 'name', label: '数据源名称', required: true },
      {
        key: 'sourceType',
        label: '类型',
        type: 'select',
        options: ['HTTP_JSON', 'SQL_READONLY'],
      },
      {
        key: 'connectionId',
        label: '远程连接',
        type: 'reference',
        reference: 'integrations',
        help: 'HTTP_JSON 使用；数据库类型请填写连接参数并引用密钥',
      },
      {
        key: 'databaseType',
        label: '数据库类型',
        type: 'select',
        options: ['MYSQL', 'TIDB', 'POSTGRESQL', 'TIMESCALEDB', 'MONGODB', 'CLICKHOUSE', 'HIVE', 'H2'],
        help: 'MySQL/TiDB/PostgreSQL/TimescaleDB 使用受控 JDBC 兼容模式；MongoDB、ClickHouse、Hive 在未安装连接器前仅显示不可用状态',
      },
      { key: 'databaseUrl', label: 'JDBC 地址', placeholder: 'jdbc:mysql://db.example.com:3306/game' },
      { key: 'databaseUsername', label: '只读账号' },
      { key: 'passwordSecretReferenceId', label: '密码密钥引用', type: 'reference', reference: 'secrets' },
      {
        key: 'configJson',
        label: '高级配置 JSON',
        type: 'textarea',
        placeholder: '{"path":"/players","headers":{}}',
        help: '仅用于路径、白名单和超时等高级设置',
      },
      { key: 'description', label: '描述', type: 'textarea' },
    ],
    columns: [
      { key: 'name', label: '名称' },
      { key: 'sourceType', label: '类型' },
      { key: 'connectionId', label: '连接' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    defaults: {
      name: '',
      sourceType: 'HTTP_JSON',
      databaseType: 'MYSQL',
      databaseUrl: '',
      connectionId: '',
      databaseUsername: '',
      passwordSecretReferenceId: '',
      configJson: '',
      description: '',
    },
  },
  'sdk-integrations': {
    title: 'SDK 集成',
    description: '仅支持内置 HTTP_JSON provider，不允许运行时加载外部代码',
    fields: [
      { key: 'name', label: '集成名称', required: true },
      { key: 'sdkType', label: 'SDK 类型', type: 'select', options: ['HTTP_JSON'] },
      { key: 'version', label: '版本' },
      { key: 'connectionId', label: '远程连接', type: 'reference', reference: 'integrations', required: true },
      {
        key: 'configJson',
        label: '配置 JSON',
        type: 'textarea',
        placeholder: '{"path":"/sdk/data","headers":{}}',
        required: true,
      },
      { key: 'description', label: '描述', type: 'textarea' },
    ],
    columns: [
      { key: 'name', label: '名称' },
      { key: 'sdkType', label: '类型' },
      { key: 'version', label: '版本' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    defaults: { name: '', sdkType: 'HTTP_JSON', version: '1', connectionId: '', configJson: '', description: '' },
  },
  'api-definitions': {
    title: '接口配置',
    description: '配置模块对应的远程 API，发布后才能被动态执行和页面引用',
    fields: [
      { key: 'name', label: '接口名称', required: true },
      { key: 'moduleKey', label: '模块标识', required: true, placeholder: 'players' },
      { key: 'connectionId', label: '远程连接', type: 'reference', reference: 'integrations', required: true },
      { key: 'method', label: '请求方法', type: 'select', options: ['GET', 'POST', 'PUT', 'PATCH', 'DELETE'] },
      {
        key: 'purpose',
        label: '接口用途',
        type: 'select',
        options: [
          'GENERAL',
          'GAME_ITEM_CATALOGUE',
          'ZONE_STATUS_PROBE',
          'GAME_PLAYER_ASSETS',
          'GAME_ITEM_GRANT_RECEIPT',
        ],
        optionLabels: {
          GENERAL: '通用',
          GAME_ITEM_CATALOGUE: '游戏物品目录',
          ZONE_STATUS_PROBE: '区服状态探测',
          GAME_PLAYER_ASSETS: '游戏角色资产',
          GAME_ITEM_GRANT_RECEIPT: '游戏发奖回执',
        },
      },
      { key: 'path', label: '请求路径', required: true, placeholder: '/v1/players/{id}' },
      { key: 'description', label: '描述', type: 'textarea' },
    ],
    columns: [
      { key: 'name', label: '名称' },
      { key: 'moduleKey', label: '模块' },
      { key: 'method', label: '方法' },
      { key: 'path', label: '路径' },
      { key: 'published', label: '发布', flag: 'published' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    actions: { publish: true },
    defaults: {
      name: '',
      moduleKey: '',
      connectionId: '',
      method: 'GET',
      purpose: 'GENERAL',
      path: '',
      description: '',
    },
  },
  parameters: {
    title: '接口参数',
    description: '为已配置的 API 定义请求参数的位置、类型和约束',
    fields: [
      { key: 'apiDefinitionId', label: 'API 定义', type: 'reference', reference: 'api-definitions', required: true },
      { key: 'name', label: '参数名', required: true, placeholder: 'playerId' },
      { key: 'location', label: '位置', type: 'select', options: ['PATH', 'QUERY', 'HEADER', 'BODY'] },
      { key: 'dataType', label: '类型', type: 'select', options: ['STRING', 'INTEGER', 'NUMBER', 'BOOLEAN', 'JSON'] },
      { key: 'required', label: '必填', type: 'checkbox' },
      { key: 'defaultValue', label: '默认值' },
      { key: 'description', label: '描述', type: 'textarea' },
    ],
    columns: [
      { key: 'apiDefinitionId', label: 'API ID' },
      { key: 'name', label: '参数名' },
      { key: 'location', label: '位置' },
      { key: 'dataType', label: '类型' },
      { key: 'required', label: '必填', badge: 'neutral' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    defaults: {
      apiDefinitionId: '',
      name: '',
      location: 'QUERY',
      dataType: 'STRING',
      required: false,
      defaultValue: '',
      description: '',
    },
  },
  bindings: {
    title: '模块绑定',
    description: '将模块与已配置的 API 按顺序绑定，动态执行按此选择接口',
    fields: [
      { key: 'moduleKey', label: '模块标识', required: true },
      { key: 'apiDefinitionId', label: 'API 定义', type: 'reference', reference: 'api-definitions', required: true },
      { key: 'sortOrder', label: '排序', type: 'number' },
    ],
    columns: [
      { key: 'moduleKey', label: '模块' },
      { key: 'apiDefinitionId', label: 'API ID' },
      { key: 'sortOrder', label: '排序' },
      { key: 'enabled', label: '状态', flag: 'enabled' },
    ],
    defaults: { moduleKey: '', apiDefinitionId: '', sortOrder: 0 },
  },
};

const display = (value: unknown) => (value == null || value === '' ? '—' : String(value));

export function ReferenceSelect({
  field,
  value,
  options,
  onChange,
}: {
  field: FieldSpec;
  value: unknown;
  options: Record<string, any>[];
  onChange: (value: string) => void;
}) {
  const [query, setQuery] = useState('');
  const normalized = query.trim().toLowerCase();
  const filtered = options.filter((option) => {
    const text = [option.name, option.title, option.moduleKey, option.resourceKey, option.id]
      .filter((item) => item != null)
      .join(' ')
      .toLowerCase();
    return !normalized || text.includes(normalized);
  });
  return (
    <div className="reference-select">
      <input
        aria-label={`${field.label}搜索`}
        value={query}
        placeholder="搜索名称或标识"
        onChange={(event) => setQuery(event.target.value)}
      />
      <select
        aria-label={field.label}
        required={field.required}
        value={String(value ?? '')}
        onChange={(event) => onChange(event.target.value)}
      >
        <option value="">请选择{field.label}</option>
        {filtered.map((option) => {
          const label = option.name || option.title || option.moduleKey || option.resourceKey || `#${option.id}`;
          const suffix = option.status ? ` · ${option.status}` : '';
          return (
            <option key={String(option.id)} value={String(option.id)}>
              {label}
              {suffix}
            </option>
          );
        })}
      </select>
      {!options.length && <small className="muted">暂无可用选项，请先完成上游配置。</small>}
      {options.length > 0 && !filtered.length && <small className="muted">没有匹配的配置。</small>}
    </div>
  );
}

export function ResourceAdmin({ resource }: { resource: keyof typeof SPECS }) {
  const spec = SPECS[resource];
  const [rows, setRows] = useState<Record<string, any>[]>([]);
  const [form, setForm] = useState<Record<string, unknown>>(spec.defaults);
  const [editing, setEditing] = useState<Record<string, any> | null>(null);
  const [busy, setBusy] = useState(true);
  const [references, setReferences] = useState<Record<string, Record<string, any>[]>>({});
  const notice = useNotice();

  const load = () => {
    setBusy(true);
    listAdmin(resource as AdminResource)
      .then(setRows)
      .catch((e) => notice.error(e, '暂时无法加载数据'))
      .finally(() => setBusy(false));
  };
  useEffect(() => {
    setEditing(null);
    setForm(spec.defaults);
    load();
    const refs = [...new Set(spec.fields.map((field) => field.reference).filter(Boolean))] as AdminResource[];
    Promise.all(refs.map(async (ref) => [ref, await listAdmin(ref)] as const))
      .then((items) => setReferences(Object.fromEntries(items)))
      .catch((e) => notice.error(e, '暂时无法加载关联配置'));
  }, [resource]);

  const reset = () => {
    setEditing(null);
    setForm(spec.defaults);
  };
  const edit = (row: Record<string, any>) => {
    setEditing(row);
    const next: Record<string, unknown> = { ...spec.defaults };
    spec.fields.forEach((field) => {
      next[field.key] = row[field.key] ?? (field.type === 'checkbox' ? false : '');
    });
    if (spec.secretValue) next.secretKey = '';
    setForm(next);
  };
  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    const payload: Record<string, unknown> = {};
    spec.fields.forEach((field) => {
      const value = form[field.key];
      if (spec.secretValue && field.key === 'secretKey' && !value) return;
      payload[field.key] = field.type === 'number' ? (value === '' || value == null ? null : Number(value)) : value;
    });
    try {
      await saveAdmin(resource as AdminResource, payload, editing?.id);
      notice.success(editing ? '配置已更新' : '配置已创建');
      reset();
      load();
    } catch (e: any) {
      notice.error(e, '保存失败');
    }
  };
  const act = async (fn: () => Promise<unknown>, message: string) => {
    try {
      await fn();
      notice.success(message);
      load();
    } catch (e: any) {
      notice.error(e, '操作失败');
    }
  };

  return (
    <>
      <div className="page-title">
        <div>
          <h1>{spec.title}</h1>
          <p>{spec.description}</p>
        </div>
        <Permission permission="config:write" roles={['ADMIN', 'OPERATOR']}>
          <button className="primary" onClick={reset}>
            <Plus size={17} />
            新建配置
          </button>
        </Permission>
      </div>
      <div className="grid two">
        <form className="panel config-form" onSubmit={submit}>
          <h3>{editing ? `编辑配置 #${editing.id}` : '创建配置'}</h3>
          {spec.fields.map((field) => (
            <label key={field.key}>
              {field.label}
              {field.type === 'textarea' ? (
                <textarea
                  rows={4}
                  required={field.required}
                  value={String(form[field.key] ?? '')}
                  placeholder={field.placeholder}
                  onChange={(e) => setForm({ ...form, [field.key]: e.target.value })}
                />
              ) : field.type === 'select' ? (
                <select
                  required={field.required}
                  value={String(form[field.key] ?? '')}
                  onChange={(e) => setForm({ ...form, [field.key]: e.target.value })}
                >
                  {field.options?.map((option) => (
                    <option key={option} value={option}>
                      {field.optionLabels?.[option] ?? option}
                    </option>
                  ))}
                </select>
              ) : field.type === 'reference' ? (
                <ReferenceSelect
                  field={field}
                  value={form[field.key]}
                  options={references[field.reference || ''] || []}
                  onChange={(value) => setForm({ ...form, [field.key]: value })}
                />
              ) : (
                <input
                  type={field.type === 'number' ? 'number' : field.type === 'password' ? 'password' : 'text'}
                  required={field.required}
                  value={String(form[field.key] ?? '')}
                  placeholder={field.placeholder}
                  onChange={(e) => setForm({ ...form, [field.key]: e.target.value })}
                />
              )}
              {field.help && (
                <small className="muted" style={{ display: 'block', marginTop: 4 }}>
                  {field.help}
                </small>
              )}
            </label>
          ))}
          <Permission permission="config:write" roles={['ADMIN', 'OPERATOR']}>
            <button className="primary" disabled={busy}>
              <Save size={16} />
              {editing ? '保存修改' : '保存'}
            </button>
          </Permission>
        </form>
        <div className="panel table-panel">
          <div className="panel-head">
            <h3>配置列表</h3>
            <span>{busy ? '加载中…' : `${rows.length} 条`}</span>
          </div>
          {!busy && !rows.length ? (
            <div className="empty-state">
              <p>还没有{spec.title}。</p>
              <span className="muted">先创建一条配置，后续页面和运行时功能才能使用。</span>
              <button className="primary" type="button" onClick={reset}>
                <Plus size={16} />
                立即创建
              </button>
            </div>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    {spec.columns.map((column) => (
                      <th key={column.key}>{column.label}</th>
                    ))}
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((row, index) => (
                    <tr key={String(row.id ?? index)}>
                      {spec.columns.map((column) => (
                        <td key={column.key}>
                          {column.flag ? (
                            <span className={'badge ' + (row[column.key] ? 'success' : 'neutral')}>
                              {row[column.key]
                                ? column.flag === 'published'
                                  ? '已发布'
                                  : column.flag === 'secretConfigured'
                                    ? '已配置'
                                    : '启用'
                                : column.flag === 'published'
                                  ? '草稿'
                                  : column.flag === 'secretConfigured'
                                    ? '未配置'
                                    : '停用'}
                            </span>
                          ) : column.key === 'required' ? (
                            row.required ? (
                              '是'
                            ) : (
                              '否'
                            )
                          ) : (
                            display(row[column.key])
                          )}
                        </td>
                      ))}
                      <td>
                        {row.id != null && (
                          <>
                            <Permission permission="config:write" roles={['ADMIN', 'OPERATOR']}>
                              <button className="outline" onClick={() => edit(row)}>
                                编辑
                              </button>
                            </Permission>
                            <Permission permission="config:write" roles={['ADMIN', 'OPERATOR']}>
                              <button
                                className="outline"
                                onClick={() =>
                                  act(
                                    () => toggleAdmin(resource as AdminResource, row.id, !row.enabled),
                                    row.enabled ? '已停用' : '已启用',
                                  )
                                }
                              >
                                <Power size={14} />
                                {row.enabled ? '停用' : '启用'}
                              </button>
                            </Permission>
                            {spec.actions?.publish && (
                              <Permission permission="config:release">
                                <button
                                  className="outline"
                                  disabled={row.published}
                                  onClick={() => act(() => publishAdmin(resource as AdminResource, row.id), '已发布')}
                                >
                                  <Upload size={14} />
                                  发布
                                </button>
                              </Permission>
                            )}
                            {spec.actions?.test && (
                              <Permission permission="connection:test">
                                <button
                                  className="outline"
                                  onClick={() => act(() => testConnection(row.id), '连接测试已执行，结果见审计')}
                                >
                                  <Plug size={14} />
                                  测试
                                </button>
                              </Permission>
                            )}
                            {resource === 'data-sources' && (
                              <Permission permission="datasource:execute">
                                <button
                                  className="outline"
                                  onClick={() =>
                                    act(
                                      () =>
                                        apiClient(`/api/admin/config/data-sources/${row.id}/test`, { method: 'POST' }),
                                      '数据源连接测试已执行',
                                    )
                                  }
                                >
                                  <Plug size={14} />
                                  测试连接
                                </button>
                              </Permission>
                            )}
                            {resource === 'data-sources' && (
                              <span className="muted" style={{ display: 'inline-block', margin: '0 8px' }}>
                                {row.lastTestedAt
                                  ? `${row.lastTestSuccess ? '连接正常' : '连接失败'} · ${String(row.lastTestedAt).replace('T', ' ').slice(0, 19)}`
                                  : '未测试'}
                              </span>
                            )}
                            <button
                              className="icon-btn danger-text"
                              onClick={() => {
                                if (window.confirm(`确定删除配置 #${row.id} 吗？此操作不可撤销。`))
                                  act(() => deleteAdmin(resource as AdminResource, row.id), '已删除');
                              }}
                            >
                              <Trash2 size={15} />
                            </button>
                          </>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      </div>
    </>
  );
}
