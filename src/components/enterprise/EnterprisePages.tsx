import { Fragment, useEffect, useState } from 'react';
import { QueryPage as Layout, DataTable, FormDrawer } from '../index';
import {
  createEnvironment,
  createGame,
  getTenantProfile,
  listEnvironments,
  listGames,
  listQuotas,
  setQuota,
  updateEnvironment,
  updateTenantProfile,
  type PlatformEnvironment,
  type PlatformGame,
  type TenantProfile,
  type TenantQuota,
} from '../../platformApi';
import {
  listResourceDefinitions,
  listQueryDefinitions,
  listQueryCatalog,
  listSelfServiceQueryCatalog,
  runSelfServiceQuery,
  requestSelfServiceExport,
  previewFederatedQuery,
  runFederatedQuery,
  saveQueryView,
  listExportJobs,
  publishResourceDefinition,
  requestExport,
  runQuery,
  saveQueryDefinition,
  type ExportJob,
  type QueryDefinition,
  type QueryPage,
  type ResourceDefinition,
} from '../../enterpriseApi';
import { useNotice } from '../../notifications';
import { useScope } from '../../scope';
import { listAdmin } from '../../adminApi';
import { listCommandDefinitions } from '../../enterpriseApi';
import { hasPermission, useAuth } from '../../auth';

function useLoad<T>(loader: () => Promise<T>, fallback: T) {
  const notice = useNotice();
  const [value, setValue] = useState<T>(fallback);
  const [loading, setLoading] = useState(true);
  const reload = () => {
    setLoading(true);
    loader()
      .then(setValue)
      .catch((e: unknown) => notice.error(e, '加载失败'))
      .finally(() => setLoading(false));
  };
  useEffect(reload, []);
  return { value, loading, reload, setValue };
}

export function EnterpriseGamesPage() {
  const scope = useScope();
  const { user } = useAuth();
  const canConfigure = !!user && hasPermission(user, 'config:write');
  const games = useLoad<PlatformGame[]>(listGames, []);
  const [selected, setSelected] = useState<number | null>(null);
  const envs = useLoad<PlatformEnvironment[]>(() => listEnvironments(selected || undefined), []);
  const [gameKey, setGameKey] = useState('');
  const [name, setName] = useState('');
  const [environmentKey, setEnvironmentKey] = useState('dev');
  const [stage, setStage] = useState('DEV');
  const notice = useNotice();
  useEffect(() => {
    if (selected) envs.reload();
  }, [selected]);
  const addGame = async () => {
    try {
      await createGame({ gameKey, name, platforms: 'PC,Mobile' });
      notice.success('游戏已创建');
      games.reload();
      await scope.refresh();
    } catch (e: unknown) {
      notice.error(e, '创建失败');
    }
  };
  const addEnvironment = async () => {
    if (!selected) return;
    try {
      await createEnvironment(selected, { environmentKey, name: `${name || '游戏'} ${stage}`, stage });
      notice.success('环境已创建');
      envs.reload();
      await scope.refresh();
    } catch (e: unknown) {
      notice.error(e, '创建失败');
    }
  };
  return (
    <Layout title="游戏与环境" description="按租户隔离的游戏产品、dev/staging/prod 环境与配额范围">
      <div className="grid-2">
        <DataTable>
          <table>
            <thead>
              <tr>
                <th>游戏 Key</th>
                <th>名称</th>
                <th>状态</th>
                <th>环境</th>
              </tr>
            </thead>
            <tbody>
              {games.value.map((game) => (
                <tr
                  key={game.id}
                  onClick={() => setSelected(game.id)}
                  className={selected === game.id ? 'selected' : ''}
                >
                  <td>
                    <code>{game.gameKey}</code>
                  </td>
                  <td>{game.name}</td>
                  <td>
                    <span className="badge">{game.status}</span>
                  </td>
                  <td>{envs.value.filter((e) => e.gameId === game.id).length}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </DataTable>
        <FormDrawer title="快速创建游戏">
          <label>
            Game Key
            <input value={gameKey} onChange={(e) => setGameKey(e.target.value)} placeholder="game.alpha" />
          </label>
          <label>
            游戏名称
            <input value={name} onChange={(e) => setName(e.target.value)} placeholder="首个游戏" />
          </label>
          <button onClick={addGame} disabled={!gameKey || !name}>
            创建游戏
          </button>
          <hr />
          <h3>为选中游戏创建环境</h3>
          <label>
            环境 Key
            <input value={environmentKey} onChange={(e) => setEnvironmentKey(e.target.value)} />
          </label>
          <label>
            阶段
            <select value={stage} onChange={(e) => setStage(e.target.value)}>
              <option>DEV</option>
              <option>STAGING</option>
              <option>PROD</option>
            </select>
          </label>
          <button onClick={addEnvironment} disabled={!selected}>
            创建环境
          </button>
        </FormDrawer>
      </div>
      {selected && (
        <DataTable>
          <h3>环境列表</h3>
          <table>
            <thead>
              <tr>
                <th>Key</th>
                <th>阶段</th>
                <th>状态</th>
                <th>数据源</th>
                <th>角色查询 API</th>
              </tr>
            </thead>
            <tbody>
              {envs.value
                .filter((e) => e.gameId === selected)
                .map((environment) => (
                  <tr key={environment.id}>
                    <td>
                      <code>{environment.environmentKey}</code>
                    </td>
                    <td>{environment.stage}</td>
                    <td>{environment.status}</td>
                    <td>{environment.dataSourceId || '—'}</td>
                    <td>
                      {canConfigure ? (
                        <PlayerLookupSetting
                          key={`${environment.id}:${environment.version}`}
                          environment={environment}
                          onSaved={(updated) =>
                            envs.setValue((rows) => rows.map((row) => (row.id === updated.id ? updated : row)))
                          }
                        />
                      ) : (
                        (environment.playerLookupBindingId ?? '未配置')
                      )}
                    </td>
                  </tr>
                ))}
            </tbody>
          </table>
        </DataTable>
      )}
    </Layout>
  );
}

function PlayerLookupSetting({
  environment,
  onSaved,
}: {
  environment: PlatformEnvironment;
  onSaved: (updated: PlatformEnvironment) => void;
}) {
  const [binding, setBinding] = useState(environment.playerLookupBindingId?.toString() ?? '');
  const [assetBinding, setAssetBinding] = useState(environment.playerAssetsBindingId?.toString() ?? '');
  const [grantKey, setGrantKey] = useState(environment.playerItemGrantCommandKey ?? '');
  const [grantCatalogue, setGrantCatalogue] = useState(environment.playerItemCatalogueBindingId?.toString() ?? '');
  const [grantLimit, setGrantLimit] = useState(environment.playerItemGrantMaxQuantity?.toString() ?? '');
  const [grantReceipt, setGrantReceipt] = useState(environment.playerItemGrantReceiptBindingId?.toString() ?? '');
  const [bindings, setBindings] = useState<{ id: number; name: string; purpose: string }[]>();
  const [commandKey, setCommandKey] = useState(environment.playerStatusCommandKey ?? '');
  const [receiptBinding, setReceiptBinding] = useState(environment.playerStatusReceiptBindingId?.toString() ?? '');
  const [chatCommandKey, setChatCommandKey] = useState(environment.playerChatCommandKey ?? '');
  const [chatReceiptBinding, setChatReceiptBinding] = useState(
    environment.playerChatReceiptBindingId?.toString() ?? '',
  );
  const [kickCommandKey, setKickCommandKey] = useState(environment.playerKickCommandKey ?? '');
  const [kickReceiptBinding, setKickReceiptBinding] = useState(
    environment.playerKickReceiptBindingId?.toString() ?? '',
  );
  const [commands, setCommands] = useState<{ key: string; name: string; kind: string }[]>();
  const [busy, setBusy] = useState(false);
  const notice = useNotice();
  const { user } = useAuth();
  const canReadCommands = !!user && hasPermission(user, 'command:read');
  async function configure() {
    setBusy(true);
    try {
      const [modules, apis, definitions] = await Promise.all([
        listAdmin('bindings'),
        listAdmin('api-definitions'),
        canReadCommands ? listCommandDefinitions() : Promise.resolve(undefined),
      ]);
      setCommands(
        definitions
          ?.filter(
            (item) =>
              ['PLAYER_STATUS', 'PLAYER_CHAT', 'PLAYER_KICK', 'PLAYER_ITEM_GRANT'].includes(item.executorKind) &&
              item.status === 'PUBLISHED',
          )
          .map((item) => ({ key: item.commandKey, name: item.name, kind: item.executorKind })),
      );
      setBindings(
        modules.flatMap((item) => {
          const api = apis.find(
            (value) => value.id === item.apiDefinitionId && value.method === 'GET' && value.published && value.enabled,
          );
          return api && item.enabled
            ? [{ id: Number(item.id), name: String(api.name), purpose: String(api.purpose ?? 'GENERAL') }]
            : [];
        }),
      );
    } catch (failure) {
      notice.error(failure, '角色查询绑定加载失败');
    } finally {
      setBusy(false);
    }
  }
  async function save() {
    setBusy(true);
    try {
      const { data } = await updateEnvironment(environment.id, {
        playerLookupBindingId: binding ? Number(binding) : null,
        playerAssetsBindingId: binding && assetBinding ? Number(assetBinding) : null,
        playerItemCatalogueBindingId: grantCatalogue ? Number(grantCatalogue) : null,
        ...(commands && {
          playerStatusCommandKey: binding && commandKey ? commandKey : null,
          playerStatusReceiptBindingId: binding && commandKey && receiptBinding ? Number(receiptBinding) : null,
          playerChatCommandKey: binding && chatCommandKey ? chatCommandKey : null,
          playerChatReceiptBindingId:
            binding && chatCommandKey && chatReceiptBinding ? Number(chatReceiptBinding) : null,
          playerKickCommandKey: binding && kickCommandKey ? kickCommandKey : null,
          playerKickReceiptBindingId:
            binding && kickCommandKey && kickReceiptBinding ? Number(kickReceiptBinding) : null,
          playerItemGrantCommandKey: binding && grantKey ? grantKey : null,
          playerItemGrantMaxQuantity: binding && grantKey ? Number(grantLimit) : null,
          playerItemGrantReceiptBindingId: binding && grantKey && grantReceipt ? Number(grantReceipt) : null,
        }),
        version: environment.version,
      });
      onSaved(data);
      setBindings(undefined);
      notice.success('角色查询绑定已保存');
    } catch (failure) {
      notice.error(failure, '角色查询绑定保存失败');
    } finally {
      setBusy(false);
    }
  }
  if (!bindings)
    return (
      <button type="button" className="outline" disabled={busy} onClick={() => void configure()}>
        {environment.playerLookupBindingId ? '修改绑定' : '配置绑定'}
      </button>
    );
  const lookupBindings = bindings.filter((item) => item.purpose === 'GENERAL');
  const assetBindings = bindings.filter((item) => item.purpose === 'GAME_PLAYER_ASSETS');
  const catalogueBindings = bindings.filter((item) => item.purpose === 'GAME_ITEM_CATALOGUE');
  const grantReceiptBindings = bindings.filter((item) => item.purpose === 'GAME_ITEM_GRANT_RECEIPT');
  const grantCommands = commands?.filter((item) => item.kind === 'PLAYER_ITEM_GRANT');
  const incompleteGrant =
    !!(grantCommands && binding && grantKey) &&
    (!grantCatalogue || !/^\d+$/.test(grantLimit) || Number(grantLimit) < 1 || Number(grantLimit) > 1_000_000);
  const moderationBindings = [
    {
      kind: 'PLAYER_STATUS',
      label: '角色状态审批命令',
      empty: '未配置角色状态命令',
      receiptLabel: '游戏回执绑定',
      key: commandKey,
      setCommandKey,
      receipt: receiptBinding,
      setReceiptBinding,
    },
    {
      kind: 'PLAYER_CHAT',
      label: '聊天状态审批命令',
      empty: '未配置聊天状态命令',
      receiptLabel: '聊天回执绑定',
      key: chatCommandKey,
      setCommandKey: setChatCommandKey,
      receipt: chatReceiptBinding,
      setReceiptBinding: setChatReceiptBinding,
    },
    {
      kind: 'PLAYER_KICK',
      label: '踢下线审批命令',
      empty: '未配置踢下线命令',
      receiptLabel: '踢下线回执绑定',
      key: kickCommandKey,
      setCommandKey: setKickCommandKey,
      receipt: kickReceiptBinding,
      setReceiptBinding: setKickReceiptBinding,
    },
  ];
  return (
    <>
      <select
        aria-label={`${environment.environmentKey} 的角色查询绑定`}
        value={binding}
        disabled={busy}
        onChange={(event) => setBinding(event.target.value)}
      >
        <option value="">未配置</option>
        {binding && !lookupBindings.some((item) => String(item.id) === binding) && (
          <option value={binding}>绑定 #{binding}</option>
        )}
        {lookupBindings.map((item) => (
          <option key={item.id} value={item.id}>
            {item.name}
          </option>
        ))}
      </select>
      <select
        aria-label={`${environment.environmentKey} 的角色资产绑定`}
        value={binding ? assetBinding : ''}
        disabled={busy || !binding}
        onChange={(event) => setAssetBinding(event.target.value)}
      >
        <option value="">未配置角色资产</option>
        {binding && assetBinding && !assetBindings.some((item) => String(item.id) === assetBinding) && (
          <option value={assetBinding}>绑定 #{assetBinding}</option>
        )}
        {assetBindings.map((item) => (
          <option key={item.id} value={item.id}>
            {item.name}
          </option>
        ))}
      </select>
      {commands &&
        moderationBindings.map((setting) => {
          const options = commands.filter((item) => item.kind === setting.kind);
          return (
            <Fragment key={setting.kind}>
              <select
                aria-label={`${environment.environmentKey} 的${setting.label}`}
                value={binding ? setting.key : ''}
                disabled={busy || !binding}
                onChange={(event) => setting.setCommandKey(event.target.value)}
              >
                <option value="">{setting.empty}</option>
                {binding && setting.key && !options.some((item) => item.key === setting.key) && (
                  <option value={setting.key}>{setting.key}</option>
                )}
                {options.map((item) => (
                  <option key={item.key} value={item.key}>
                    {item.name}
                  </option>
                ))}
              </select>
              {binding && setting.key && (
                <select
                  aria-label={`${environment.environmentKey} 的${setting.receiptLabel}`}
                  value={setting.receipt}
                  disabled={busy}
                  onChange={(event) => setting.setReceiptBinding(event.target.value)}
                >
                  <option value="">未配置游戏回执查询</option>
                  {setting.receipt && !lookupBindings.some((item) => String(item.id) === setting.receipt) && (
                    <option value={setting.receipt}>绑定 #{setting.receipt}</option>
                  )}
                  {lookupBindings.map((item) => (
                    <option key={item.id} value={item.id}>
                      {item.name}
                    </option>
                  ))}
                </select>
              )}
            </Fragment>
          );
        })}
      <select
        aria-label={`${environment.environmentKey} 的发奖物品目录`}
        value={grantCatalogue}
        disabled={busy}
        onChange={(event) => setGrantCatalogue(event.target.value)}
      >
        <option value="">选择发奖物品目录</option>
        {grantCatalogue && !catalogueBindings.some((item) => String(item.id) === grantCatalogue) && (
          <option value={grantCatalogue}>绑定 #{grantCatalogue}</option>
        )}
        {catalogueBindings.map((item) => (
          <option key={item.id} value={item.id}>
            {item.name}
          </option>
        ))}
      </select>
      {grantCommands && (
        <>
          <select
            aria-label={`${environment.environmentKey} 的物品发放审批命令`}
            value={binding ? grantKey : ''}
            disabled={busy || !binding}
            onChange={(event) => setGrantKey(event.target.value)}
          >
            <option value="">未配置物品发放</option>
            {binding && grantKey && !grantCommands.some((item) => item.key === grantKey) && (
              <option value={grantKey}>{grantKey}</option>
            )}
            {grantCommands.map((item) => (
              <option key={item.key} value={item.key}>
                {item.name}
              </option>
            ))}
          </select>
          {binding && grantKey && (
            <>
              <label>
                单次发放额度
                <input
                  type="number"
                  aria-label={`${environment.environmentKey} 的单次发放额度`}
                  min="1"
                  max="1000000"
                  value={grantLimit}
                  disabled={busy}
                  onChange={(event) => setGrantLimit(event.target.value)}
                />
              </label>
              <select
                aria-label={`${environment.environmentKey} 的发奖回执绑定`}
                value={grantReceipt}
                disabled={busy}
                onChange={(event) => setGrantReceipt(event.target.value)}
              >
                <option value="">未配置发奖回执</option>
                {grantReceipt && !grantReceiptBindings.some((item) => String(item.id) === grantReceipt) && (
                  <option value={grantReceipt}>绑定 #{grantReceipt}</option>
                )}
                {grantReceiptBindings.map((item) => (
                  <option key={item.id} value={item.id}>
                    {item.name}
                  </option>
                ))}
              </select>
            </>
          )}
        </>
      )}
      <button
        type="button"
        className="primary"
        disabled={
          busy ||
          incompleteGrant ||
          (binding === (environment.playerLookupBindingId?.toString() ?? '') &&
            assetBinding === (environment.playerAssetsBindingId?.toString() ?? '') &&
            grantKey === (environment.playerItemGrantCommandKey ?? '') &&
            grantCatalogue === (environment.playerItemCatalogueBindingId?.toString() ?? '') &&
            grantLimit === (environment.playerItemGrantMaxQuantity?.toString() ?? '') &&
            grantReceipt === (environment.playerItemGrantReceiptBindingId?.toString() ?? '') &&
            commandKey === (environment.playerStatusCommandKey ?? '') &&
            receiptBinding === (environment.playerStatusReceiptBindingId?.toString() ?? '') &&
            chatCommandKey === (environment.playerChatCommandKey ?? '') &&
            chatReceiptBinding === (environment.playerChatReceiptBindingId?.toString() ?? '') &&
            kickCommandKey === (environment.playerKickCommandKey ?? '') &&
            kickReceiptBinding === (environment.playerKickReceiptBindingId?.toString() ?? ''))
        }
        onClick={() => void save()}
      >
        保存绑定
      </button>
      <button
        type="button"
        className="outline"
        disabled={busy}
        onClick={() => {
          setBinding(environment.playerLookupBindingId?.toString() ?? '');
          setAssetBinding(environment.playerAssetsBindingId?.toString() ?? '');
          setGrantKey(environment.playerItemGrantCommandKey ?? '');
          setGrantCatalogue(environment.playerItemCatalogueBindingId?.toString() ?? '');
          setGrantLimit(environment.playerItemGrantMaxQuantity?.toString() ?? '');
          setGrantReceipt(environment.playerItemGrantReceiptBindingId?.toString() ?? '');
          setCommandKey(environment.playerStatusCommandKey ?? '');
          setReceiptBinding(environment.playerStatusReceiptBindingId?.toString() ?? '');
          setChatCommandKey(environment.playerChatCommandKey ?? '');
          setChatReceiptBinding(environment.playerChatReceiptBindingId?.toString() ?? '');
          setKickCommandKey(environment.playerKickCommandKey ?? '');
          setKickReceiptBinding(environment.playerKickReceiptBindingId?.toString() ?? '');
          setBindings(undefined);
        }}
      >
        取消
      </button>
    </>
  );
}

export function TenantSettingsPage() {
  const tenant = useLoad<TenantProfile | null>(() => getTenantProfile(), null);
  const quotas = useLoad<TenantQuota[]>(listQuotas, []);
  const [form, setForm] = useState<Record<string, string>>({});
  const notice = useNotice();
  useEffect(() => {
    if (tenant.value)
      setForm({
        name: tenant.value.name,
        timezone: tenant.value.timezone,
        locale: tenant.value.locale,
        currency: tenant.value.currency,
        dataRegion: tenant.value.dataRegion,
      });
  }, [tenant.value]);
  const save = async () => {
    try {
      await updateTenantProfile(form);
      notice.success('租户配置已保存');
      tenant.reload();
    } catch (e: unknown) {
      notice.error(e, '保存失败');
    }
  };
  return (
    <Layout title="租户设置" description="语言、时区、数据区域、套餐和执行配额的自洽管理">
      <div className="grid-2">
        <FormDrawer title="基础配置">
          {['name', 'timezone', 'locale', 'currency', 'dataRegion'].map((key) => (
            <label key={key}>
              {key}
              <input value={form[key] || ''} onChange={(e) => setForm({ ...form, [key]: e.target.value })} />
            </label>
          ))}
          <button onClick={save}>保存租户配置</button>
        </FormDrawer>
        <DataTable>
          <table>
            <thead>
              <tr>
                <th>配额</th>
                <th>已用</th>
                <th>上限</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {quotas.value.map((q) => (
                <QuotaRow key={q.quotaKey} quota={q} onSaved={quotas.reload} />
              ))}
            </tbody>
          </table>
        </DataTable>
      </div>
    </Layout>
  );
}
function QuotaRow({ quota, onSaved }: { quota: TenantQuota; onSaved: () => void }) {
  const notice = useNotice();
  const [limit, setLimit] = useState(String(quota.limitValue));
  const save = async () => {
    try {
      await setQuota(quota.quotaKey, Number(limit), quota.enforced);
      notice.success('配额已更新');
      onSaved();
    } catch (e: unknown) {
      notice.error(e, '配额更新失败');
    }
  };
  return (
    <tr>
      <td>
        <code>{quota.quotaKey}</code>
      </td>
      <td>{quota.usedValue}</td>
      <td>
        <input value={limit} onChange={(e) => setLimit(e.target.value)} />
      </td>
      <td>
        <button onClick={save}>更新</button>
      </td>
    </tr>
  );
}

export function ResourceRegistryPage() {
  const resources = useLoad<ResourceDefinition[]>(listResourceDefinitions, []);
  const [selected, setSelected] = useState<ResourceDefinition | null>(null);
  const notice = useNotice();
  const publish = async () => {
    if (!selected) return;
    try {
      await publishResourceDefinition(selected.id, '管理员发布');
      notice.success('资源已发布');
      resources.reload();
    } catch (e: unknown) {
      notice.error(e, '发布失败');
    }
  };
  return (
    <Layout title="资源注册表" description="统一 Resource Definition、版本快照、引用图与发布回滚">
      <DataTable>
        <table>
          <thead>
            <tr>
              <th>Key</th>
              <th>Kind</th>
              <th>Scope</th>
              <th>Status</th>
              <th>版本</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {resources.value.map((resource) => (
              <tr key={resource.id} onClick={() => setSelected(resource)}>
                <td>
                  <code>{resource.resourceKey}</code>
                </td>
                <td>{resource.kind}</td>
                <td>{resource.scope}</td>
                <td>
                  <span className="badge">{resource.status}</span>
                </td>
                <td>{resource.version}</td>
                <td>{selected?.id === resource.id && <button onClick={publish}>发布</button>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </DataTable>
    </Layout>
  );
}

export function QueryStudioPage() {
  const definitions = useLoad<QueryDefinition[]>(listQueryDefinitions, []);
  const catalog = useLoad(listQueryCatalog, []);
  const notice = useNotice();
  const [selected, setSelected] = useState('');
  const [query, setQuery] = useState<QueryPage | null>(null);
  const [name, setName] = useState('');
  const [queryKey, setQueryKey] = useState('');
  const [source, setSource] = useState('');
  const [fields, setFields] = useState<string[]>([]);
  const [filters, setFilters] = useState<Array<{ field: string; operator: string; value: string }>>([]);
  const [sort, setSort] = useState<string[]>([]);
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);
  const [cache, setCache] = useState(true);
  const [cacheTtlSeconds, setCacheTtlSeconds] = useState(30);
  const [busy, setBusy] = useState(false);
  const [federated, setFederated] = useState(false);
  const [federationRight, setFederationRight] = useState('');
  const [federationLeftKey, setFederationLeftKey] = useState('id');
  const [federationRightKey, setFederationRightKey] = useState('id');
  const [federationJoin, setFederationJoin] = useState('LEFT');
  const [federationPlan, setFederationPlan] = useState<any>(null);
  const [federationResult, setFederationResult] = useState<any>(null);
  const currentSource = catalog.value.find((item) => item.key === source);
  const loadDefinition = (key: string) => {
    const definition = definitions.value.find((item) => item.queryKey === key);
    if (!definition) return;
    setSelected(key);
    setQueryKey(definition.queryKey);
    setName(definition.name);
    setSource(definition.sourceRef || '');
    try {
      const spec = JSON.parse(definition.definitionJson);
      setFields(spec.fields || []);
      setFilters(
        (spec.filters || []).map((item: any) => ({
          field: item.field || '',
          operator: item.operator || 'EQ',
          value: String(item.value ?? ''),
        })),
      );
      setSort(Array.isArray(spec.sort) ? spec.sort : []);
      setPageSize(Number(spec.pageSize || 20));
      setCacheTtlSeconds(Number(spec.cacheTtlSeconds || 30));
    } catch {
      setFields([]);
      setFilters([]);
      setSort([]);
    }
  };
  const run = async (nextPage = page) => {
    if (!selected) return;
    setBusy(true);
    try {
      if (federated && federationRight) {
        const config = {
          leftQueryKey: selected,
          rightQueryKey: federationRight,
          leftKey: federationLeftKey,
          rightKey: federationRightKey,
          joinType: federationJoin,
          maxRows: pageSize,
          cache,
        };
        const federatedResult = await runFederatedQuery(config);
        setFederationPlan(federatedResult);
        setFederationResult(federatedResult);
      } else {
        setQuery(
          (await runSelfServiceQuery(selected, {
            page: nextPage,
            pageSize,
            cache,
            filters: filters.filter((item) => item.field),
            sort,
            cacheTtlSeconds,
          })) as QueryPage,
        );
        setPage(nextPage);
      }
    } catch (e: unknown) {
      notice.error(e, federated ? '组合查询失败' : '查询失败');
    } finally {
      setBusy(false);
    }
  };
  const save = async () => {
    if (!queryKey || !source || !fields.length) {
      notice.error(new Error('请先选择数据源、字段和查询标识'), '查询配置不完整');
      return;
    }
    try {
      await saveQueryDefinition({
        queryKey,
        name: name || queryKey,
        source,
        sourceKind: 'JPA',
        definition: {
          visual: true,
          fields,
          filters: filters
            .filter((item) => item.field)
            .map((item) => ({
              ...item,
              value: item.operator === 'IN' ? item.value.split(',').map((value) => value.trim()) : item.value,
            })),
          sort,
          pageSize,
          cacheable: cache,
          cacheTtlSeconds,
        },
      });
      notice.success('查询已保存');
      definitions.reload();
      setSelected(queryKey);
    } catch (e: unknown) {
      notice.error(e, '查询保存失败');
    }
  };
  const saveView = async () => {
    if (!selected) return;
    try {
      await saveQueryView(
        selected,
        { viewKey: `${selected}-view-${Date.now()}`, name: `${name || selected}视图`, filters },
        false,
      );
      notice.success('视图已保存');
    } catch (e: unknown) {
      notice.error(e, '视图保存失败');
    }
  };
  const addFilter = () =>
    setFilters((current) => [
      ...current,
      { field: currentSource?.fields.find((item) => item.filterable)?.name || '', operator: 'EQ', value: '' },
    ]);
  return (
    <Layout
      title="通用查询"
      description="通过选择器配置数据源、字段、过滤、排序、分页、缓存和导出，不需要编写 SQL 或 JSON。"
    >
      <div className="query-studio-grid">
        <aside className="panel query-catalog">
          <div className="panel-head">
            <h3>查询目录</h3>
            <button
              className="outline"
              onClick={() => {
                setSelected('');
                setQuery(null);
                setQueryKey('');
                setName('');
                setSource('');
                setFields([]);
                setFilters([]);
                setSort([]);
              }}
            >
              新建
            </button>
          </div>
          {definitions.value.map((definition) => (
            <button
              className={selected === definition.queryKey ? 'query-item active' : 'query-item'}
              key={definition.id}
              onClick={() => loadDefinition(definition.queryKey)}
            >
              <b>{definition.name}</b>
              <small>
                {definition.queryKey} · {definition.status}
              </small>
            </button>
          ))}
          {!definitions.value.length && <p className="muted">暂无已保存查询</p>}
        </aside>
        <section className="panel query-builder">
          <div className="panel-head">
            <div>
              <h3>可视化构建器</h3>
              <span>当前作用域和数据权限由服务端强制校验</span>
            </div>
            <div className="op-actions">
              <button className="outline" onClick={saveView} disabled={!selected}>
                保存视图
              </button>
              <button className="primary" onClick={save} disabled={busy}>
                保存查询
              </button>
            </div>
          </div>
          <div className="inline-fields">
            <label>
              查询标识
              <input value={queryKey} onChange={(e) => setQueryKey(e.target.value)} placeholder="player-overview" />
            </label>
            <label>
              查询名称
              <input value={name} onChange={(e) => setName(e.target.value)} placeholder="玩家概览" />
            </label>
          </div>
          <label>
            数据源实体
            <select
              value={source}
              onChange={(e) => {
                setSource(e.target.value);
                setFields([]);
                setFilters([]);
                setSort([]);
              }}
            >
              <option value="">请选择实体</option>
              {catalog.value.map((item) => (
                <option key={item.key} value={item.key}>
                  {item.label}
                </option>
              ))}
            </select>
          </label>
          {currentSource && (
            <>
              <div className="query-section">
                <div className="panel-head">
                  <b>字段</b>
                  <span>勾选需要展示的列</span>
                </div>
                <div className="query-check-grid">
                  {currentSource.fields
                    .filter((field) => field.exportable)
                    .map((field) => (
                      <label className="checkbox-label" key={field.name}>
                        <input
                          type="checkbox"
                          checked={fields.includes(field.name)}
                          onChange={(e) =>
                            setFields((current) =>
                              e.target.checked
                                ? [...current, field.name]
                                : current.filter((name) => name !== field.name),
                            )
                          }
                        />
                        {field.name}
                        <small className="muted">{field.type}</small>
                      </label>
                    ))}
                </div>
              </div>
              <div className="query-section">
                <div className="panel-head">
                  <b>过滤条件</b>
                  <button className="outline" type="button" onClick={addFilter}>
                    添加条件
                  </button>
                </div>
                {filters.map((filter, index) => (
                  <div className="query-filter-row" key={index}>
                    <select
                      value={filter.field}
                      onChange={(e) =>
                        setFilters((current) =>
                          current.map((item, i) => (i === index ? { ...item, field: e.target.value } : item)),
                        )
                      }
                    >
                      <option value="">字段</option>
                      {currentSource.fields
                        .filter((field) => field.filterable)
                        .map((field) => (
                          <option key={field.name}>{field.name}</option>
                        ))}
                    </select>
                    <select
                      value={filter.operator}
                      onChange={(e) =>
                        setFilters((current) =>
                          current.map((item, i) => (i === index ? { ...item, operator: e.target.value } : item)),
                        )
                      }
                    >
                      {currentSource.operators.map((operator) => (
                        <option key={operator}>{operator}</option>
                      ))}
                    </select>
                    {!['IS_NULL', 'NOT_NULL'].includes(filter.operator) && (
                      <input
                        value={filter.value}
                        placeholder={filter.operator === 'IN' ? '逗号分隔多个值' : '值'}
                        onChange={(e) =>
                          setFilters((current) =>
                            current.map((item, i) => (i === index ? { ...item, value: e.target.value } : item)),
                          )
                        }
                      />
                    )}
                    <button
                      className="icon-btn danger-text"
                      onClick={() => setFilters((current) => current.filter((_, i) => i !== index))}
                    >
                      删除
                    </button>
                  </div>
                ))}
              </div>
              <div className="query-section">
                <div className="panel-head">
                  <b>排序</b>
                </div>
                <div className="query-sort-list">
                  {currentSource.fields
                    .filter((field) => field.sortable)
                    .map((field) => (
                      <label className="checkbox-label" key={field.name}>
                        <input
                          type="checkbox"
                          checked={sort.includes(field.name) || sort.includes(`-${field.name}`)}
                          onChange={(e) =>
                            setSort((current) =>
                              e.target.checked
                                ? [...current, field.name]
                                : current.filter((item) => item !== field.name && item !== `-${field.name}`),
                            )
                          }
                        />
                        {field.name}
                        <select
                          value={sort.includes(`-${field.name}`) ? 'DESC' : 'ASC'}
                          onChange={(e) =>
                            setSort((current) => [
                              ...current.filter((item) => item !== field.name && item !== `-${field.name}`),
                              e.target.value === 'DESC' ? `-${field.name}` : field.name,
                            ])
                          }
                        >
                          <option>ASC</option>
                          <option>DESC</option>
                        </select>
                      </label>
                    ))}
                </div>
              </div>
            </>
          )}
          <div className="inline-fields">
            <label>
              每页条数
              <select value={pageSize} onChange={(e) => setPageSize(Number(e.target.value))}>
                <option value="10">10</option>
                <option value="20">20</option>
                <option value="50">50</option>
                <option value="100">100</option>
              </select>
            </label>
            <label>
              缓存秒数
              <input
                type="number"
                min="0"
                max="3600"
                value={cacheTtlSeconds}
                onChange={(e) => setCacheTtlSeconds(Number(e.target.value))}
              />
            </label>
          </div>
          <label className="checkbox-label">
            <input type="checkbox" checked={cache} onChange={(e) => setCache(e.target.checked)} />
            允许缓存查询结果
          </label>
          <div className="op-actions">
            <label className="checkbox-label">
              <input type="checkbox" checked={federated} onChange={(e) => setFederated(e.target.checked)} />
              组合查询
            </label>
            <button className="primary" onClick={() => run(0)} disabled={busy || !selected}>
              {busy ? '查询中…' : federated ? '运行组合查询' : '运行查询'}
            </button>
            {!federated && (
              <button
                className="outline"
                onClick={async () => {
                  try {
                    await requestSelfServiceExport(selected, { page: 0, pageSize: pageSize, cache, filters, sort });
                    notice.success('导出申请已提交，敏感/大结果可能需要审批');
                  } catch (e) {
                    notice.error(e, '导出申请失败');
                  }
                }}
                disabled={!selected}
              >
                申请导出
              </button>
            )}
          </div>
          {federated && (
            <div className="query-section federation-builder">
              <div className="panel-head">
                <b>受控跨源组合</b>
                <span>仅调用已授权查询，不支持 SQL、URL 或脚本</span>
              </div>
              <label>
                右侧查询
                <select value={federationRight} onChange={(e) => setFederationRight(e.target.value)}>
                  <option value="">请选择已授权查询</option>
                  {definitions.value
                    .filter((d) => d.queryKey !== selected)
                    .map((d) => (
                      <option key={d.queryKey} value={d.queryKey}>
                        {d.name}
                      </option>
                    ))}
                </select>
              </label>
              <div className="inline-fields">
                <label>
                  左字段
                  <input value={federationLeftKey} onChange={(e) => setFederationLeftKey(e.target.value)} />
                </label>
                <label>
                  右字段
                  <input value={federationRightKey} onChange={(e) => setFederationRightKey(e.target.value)} />
                </label>
                <label>
                  连接方式
                  <select value={federationJoin} onChange={(e) => setFederationJoin(e.target.value)}>
                    <option>LEFT</option>
                    <option>INNER</option>
                  </select>
                </label>
              </div>
              <button
                className="outline"
                disabled={!selected || !federationRight}
                onClick={async () => {
                  try {
                    setFederationPlan(
                      await previewFederatedQuery({
                        leftQueryKey: selected,
                        rightQueryKey: federationRight,
                        leftKey: federationLeftKey,
                        rightKey: federationRightKey,
                        joinType: federationJoin,
                        maxRows: pageSize,
                      }),
                    );
                    notice.success('组合查询计划校验通过');
                  } catch (e) {
                    notice.error(e, '组合查询预览失败');
                  }
                }}
              >
                预览组合计划
              </button>
              {federationPlan && (
                <div className="op-preview valid">
                  <b>计划已验证</b>
                  <span>
                    {federationPlan.plan || '受控哈希连接'} · 最大 {federationPlan.maxRows || pageSize} 行
                  </span>
                </div>
              )}
            </div>
          )}
        </section>
        <section className="panel query-results">
          <div className="panel-head">
            <div>
              <h3>查询结果</h3>
              <span>
                {query ? `共 ${query.total} 条 · ${query.cached ? '缓存命中' : '实时查询'}` : '配置查询后运行'}
              </span>
            </div>
          </div>
          {query ? (
            <>
              <div className="table-scroll">
                <table>
                  <thead>
                    <tr>
                      {query.columns.map((column) => (
                        <th key={column}>{column}</th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    {query.rows.map((row, index) => (
                      <tr key={index}>
                        {query.columns.map((column) => (
                          <td key={column}>{String(row[column] ?? '—')}</td>
                        ))}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <div className="pagination">
                <button className="outline" disabled={page === 0 || busy} onClick={() => run(page - 1)}>
                  上一页
                </button>
                <span>
                  第 {page + 1} 页 · 每页 {query.pageSize}
                </span>
                <button
                  className="outline"
                  disabled={(page + 1) * query.pageSize >= query.total || busy}
                  onClick={() => run(page + 1)}
                >
                  下一页
                </button>
              </div>
            </>
          ) : federationResult ? (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    {(federationResult.columns || []).map((column: string) => (
                      <th key={column}>{column}</th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {(federationResult.rows || []).map((row: any, index: number) => (
                    <tr key={index}>
                      {(federationResult.columns || []).map((column: string) => (
                        <td key={column}>{String(row[column] ?? '—')}</td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
              <p className="muted">跨源结果 {federationResult.total || 0} 条 · 已应用字段脱敏和行数限制</p>
            </div>
          ) : federationPlan ? (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    {(federationPlan.columns || []).map((column: string) => (
                      <th key={column}>{column}</th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {(federationPlan.rows || []).map((row: any, index: number) => (
                    <tr key={index}>
                      {(federationPlan.columns || []).map((column: string) => (
                        <td key={column}>{String(row[column] ?? '—')}</td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
              <p className="muted">跨源结果 {federationPlan.total || 0} 条 · 已应用字段脱敏和行数限制</p>
            </div>
          ) : (
            <div className="empty-state">
              <p>暂无结果</p>
              <span className="muted">选择实体和字段后运行查询。</span>
            </div>
          )}
        </section>
      </div>
    </Layout>
  );
}

export { CommandCenterPage } from './CommandCenterPage';

export { ExportsPage } from './ExportsPage';

export { WorkflowStudioPage } from './WorkflowStudioPage';
export { ConnectorsPage } from './ConnectorsPage';
export { SecurityGovernancePage } from './SecurityGovernancePage';
