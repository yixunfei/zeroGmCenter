import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { ConnectionsPanel } from './ConnectionsPanel';
import {
  connectionReferences,
  deleteConnection,
  listConnections,
  rotateConnectionCredentials,
  saveConnection,
  testConnection,
} from '../api';
import type { Connection, ConnectionReferences, ConnectionSettings, ConnectorType } from '../types';

vi.mock('../api', () => ({
  listConnections: vi.fn(),
  deleteConnection: vi.fn(),
  saveConnection: vi.fn(),
  rotateConnectionCredentials: vi.fn(),
  connectionReferences: vi.fn().mockResolvedValue({
    datasets: 0,
    bindings: 0,
    routes: 0,
    zones: 0,
    environments: 0,
  } as ConnectionReferences),
  testConnection: vi.fn(),
  connectionHistory: vi.fn().mockResolvedValue([]),
  listObjects: vi.fn().mockResolvedValue([]),
  objectFields: vi.fn(),
  previewObject: vi.fn(),
}));
vi.mock('../../notifications', () => ({ useNotice: () => ({ success: vi.fn(), error: vi.fn() }) }));
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const settings = (databaseType: ConnectorType): ConnectionSettings => ({
  databaseType,
  host: databaseType === 'HTTP_JSON' ? '' : 'db.local',
  port: 3306,
  databaseName: 'game',
  username: 'reader',
  authDatabase: '',
  tls: false,
  allowPublicKeyRetrieval: false,
  remoteConnectionId: null,
  timeoutSeconds: 10,
});
const conn = (id: number, name: string, overrides: Partial<Connection> = {}): Connection =>
  ({
    id,
    name,
    description: '',
    enabled: true,
    version: 3,
    passwordConfigured: true,
    lastTestedAt: null,
    lastTestSuccess: null,
    lastTestError: null,
    settings: settings('MYSQL'),
    ...overrides,
  }) as Connection;
const withType = (item: Connection, databaseType: ConnectorType): Connection => ({
  ...item,
  settings: { ...item.settings, databaseType },
});

const passed = withType(conn(1, '玩家主库'), 'MYSQL');
passed.lastTestedAt = '2026-09-16T09:30:00Z';
passed.lastTestSuccess = true;
const failed = withType(conn(2, '日志 Mongo'), 'MONGODB');
failed.lastTestedAt = '2026-09-16T10:00:00Z';
failed.lastTestSuccess = false;
failed.lastTestError = '连接超时';
const httpConfigOnly = withType(conn(3, '在线玩家 API'), 'HTTP_JSON');
httpConfigOnly.lastTestedAt = '2026-09-16T11:20:00Z';
httpConfigOnly.lastTestSuccess = null;
const unverified = withType(conn(4, '事件分析'), 'CLICKHOUSE');
const disabledPassed = withType(conn(5, '旧 ES 索引'), 'ELASTICSEARCH');
disabledPassed.enabled = false;
disabledPassed.lastTestedAt = '2026-09-15T08:00:00Z';
disabledPassed.lastTestSuccess = true;
const fixtures = [passed, failed, httpConfigOnly, unverified, disabledPassed];

const loadList = (items: Connection[] = fixtures) => vi.mocked(listConnections).mockResolvedValue(items);
const cardOf = (name: string) => screen.getByText(name).closest('article') as HTMLElement;

it('shows accurate status, last check time and check kind for every connection', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  expect(within(cardOf('玩家主库')).getByText('最近验证通过')).toBeTruthy();
  expect(within(cardOf('日志 Mongo')).getByText('验证失败')).toBeTruthy();
  expect(within(cardOf('在线玩家 API')).getByText('配置已验证，待资源预览')).toBeTruthy();
  expect(within(cardOf('事件分析')).getByText('待验证')).toBeTruthy();
  expect(within(cardOf('旧 ES 索引')).getByText('已停用')).toBeTruthy();
  expect(screen.getAllByText('最近检查', { exact: false }).length).toBe(4);
  expect(within(cardOf('玩家主库')).getByText(/资源读取验证/)).toBeTruthy();
  expect(within(cardOf('日志 Mongo')).getByText(/资源读取验证/)).toBeTruthy();
  expect(within(cardOf('旧 ES 索引')).getByText(/资源读取验证/)).toBeTruthy();
  expect(within(cardOf('在线玩家 API')).getByText(/配置验证/)).toBeTruthy();
  expect(within(cardOf('事件分析')).getByText('尚未检查')).toBeTruthy();
  expect(within(cardOf('日志 Mongo')).getByText('连接超时')).toBeTruthy();
  expect(screen.getByText('5 / 5 个连接')).toBeTruthy();
});

it('filters by name only and restores after clearing the search', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  const search = screen.getByLabelText('按名称搜索连接');
  fireEvent.change(search, { target: { value: '玩家' } });
  expect(screen.getByText('玩家主库')).toBeTruthy();
  expect(screen.getByText('在线玩家 API')).toBeTruthy();
  expect(screen.queryByText('日志 Mongo')).toBeNull();
  expect(screen.getByText('2 / 5 个连接')).toBeTruthy();
  fireEvent.change(search, { target: { value: 'MySQL' } });
  expect(screen.queryByText('玩家主库')).toBeNull();
  expect(screen.getByText('没有符合筛选条件的连接')).toBeTruthy();
  fireEvent.change(search, { target: { value: '' } });
  expect(screen.getByText('5 / 5 个连接')).toBeTruthy();
  expect(screen.queryByText('没有符合筛选条件的连接')).toBeNull();
});

it('combines type, verification and enabled filters and clears them in one click', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.change(screen.getByLabelText('筛选数据库类型'), { target: { value: 'MYSQL' } });
  fireEvent.change(screen.getByLabelText('筛选验证状态'), { target: { value: 'PASSED' } });
  expect(screen.getByText('玩家主库')).toBeTruthy();
  expect(screen.queryByText('旧 ES 索引')).toBeNull();
  fireEvent.change(screen.getByLabelText('筛选启用状态'), { target: { value: 'DISABLED' } });
  expect(screen.getByText('没有符合筛选条件的连接')).toBeTruthy();
  fireEvent.click(screen.getAllByRole('button', { name: '清空筛选' })[0]);
  expect(screen.getByText('5 / 5 个连接')).toBeTruthy();
  expect(screen.getByText('旧 ES 索引')).toBeTruthy();
});

it('filters disabled connections that were previously verified by their verification state', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.change(screen.getByLabelText('筛选验证状态'), { target: { value: 'PASSED' } });
  fireEvent.change(screen.getByLabelText('筛选启用状态'), { target: { value: 'DISABLED' } });
  expect(screen.getByText('旧 ES 索引')).toBeTruthy();
  expect(within(cardOf('旧 ES 索引')).getByText('已停用')).toBeTruthy();
  expect(screen.getByText('1 / 5 个连接')).toBeTruthy();
});

it('distinguishes an empty connection list from a filter miss', async () => {
  loadList([]);
  render(<ConnectionsPanel />);
  await screen.findByText('让业务数据在这里汇合');
  expect(screen.queryByLabelText('按名称搜索连接')).toBeNull();
  expect(screen.queryByText('没有符合筛选条件的连接')).toBeNull();
});

it('updates the shown state after a verification refresh', async () => {
  vi.mocked(listConnections)
    .mockResolvedValueOnce([unverified])
    .mockResolvedValueOnce([{ ...unverified, lastTestedAt: '2026-09-17T01:02:03Z', lastTestSuccess: true }]);
  vi.mocked(testConnection).mockResolvedValue({
    verification: 'ENDPOINT',
    success: true,
    message: '连接正常',
    serverVersion: '8',
    extensionReady: true,
    latencyMs: 12,
  });
  render(<ConnectionsPanel />);
  await screen.findByText('事件分析');
  expect(screen.getByText('待验证')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '验证 事件分析' }));
  await screen.findByText('最近验证通过');
  expect(screen.getByText(/资源读取验证/)).toBeTruthy();
  expect(screen.queryByText('待验证')).toBeNull();
});

it('keeps the inspector aligned with a refreshed list and closes it when the connection disappears', async () => {
  loadList([passed]);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.click(screen.getAllByRole('button', { name: '浏览数据' })[0]);
  await screen.findByText('EXPLORE & MAP');
  vi.mocked(listConnections).mockResolvedValue([{ ...passed, name: '玩家主库（新）', version: 4 }]);
  fireEvent.click(screen.getByRole('button', { name: '刷新数据连接' }));
  await screen.findByText('玩家主库（新）');
  expect(screen.getByText('EXPLORE & MAP')).toBeTruthy();
  vi.mocked(listConnections).mockResolvedValue([failed]);
  fireEvent.click(screen.getByRole('button', { name: '刷新数据连接' }));
  await screen.findByText('日志 Mongo');
  await waitFor(() => expect(screen.queryByText('EXPLORE & MAP')).toBeNull());
});

it('closes the inspector when filters hide the selected connection and keeps it closed after clearing', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.click(screen.getAllByRole('button', { name: '浏览数据' })[0]);
  await screen.findByText('EXPLORE & MAP');
  fireEvent.change(screen.getByLabelText('筛选数据库类型'), { target: { value: 'MONGODB' } });
  await screen.findByText('日志 Mongo');
  await waitFor(() => expect(screen.queryByText('EXPLORE & MAP')).toBeNull());
  fireEvent.click(screen.getAllByRole('button', { name: '清空筛选' })[0]);
  await screen.findByText('5 / 5 个连接');
  expect(screen.getByText('玩家主库')).toBeTruthy();
  expect(screen.queryByText('EXPLORE & MAP')).toBeNull();
});

it('keeps filter selections while the list refreshes', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.change(screen.getByLabelText('筛选数据库类型'), { target: { value: 'MONGODB' } });
  expect(screen.queryByText('玩家主库')).toBeNull();
  vi.mocked(listConnections).mockResolvedValue([...fixtures]);
  fireEvent.click(screen.getByRole('button', { name: '刷新数据连接' }));
  await screen.findByText('日志 Mongo');
  expect(screen.queryByText('玩家主库')).toBeNull();
  expect(screen.getByText('1 / 5 个连接')).toBeTruthy();
});

it('shows the inline error only for connections that failed their last check', async () => {
  loadList();
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  expect(within(cardOf('日志 Mongo')).getByText('连接超时')).toBeTruthy();
  expect(within(cardOf('玩家主库')).queryByText('连接超时')).toBeNull();
});

const noReferences: ConnectionReferences = { datasets: 0, bindings: 0, routes: 0, zones: 0, environments: 0 };
const openDeleteDialog = async (item: Connection) => {
  fireEvent.click(screen.getByRole('button', { name: `删除 ${item.name}` }));
  await screen.findByRole('dialog');
};

it('shows the real reference impact and blocks deletion while references exist', async () => {
  loadList([passed]);
  vi.mocked(connectionReferences).mockResolvedValue({
    datasets: 2,
    bindings: 3,
    routes: 0,
    zones: 1,
    environments: 0,
  });
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  await openDeleteDialog(passed);
  expect(screen.getByText('删除连接「玩家主库」')).toBeTruthy();
  expect(screen.getByText('数据集 2 项')).toBeTruthy();
  expect(screen.getByText('数据集绑定 3 项')).toBeTruthy();
  expect(screen.getByText('区服 1 项')).toBeTruthy();
  expect(screen.queryByText('路由')).toBeNull();
  expect(screen.queryByRole('button', { name: '确认删除' })).toBeNull();
  expect(screen.getByRole('button', { name: '知道了' })).toBeTruthy();
  expect(deleteConnection).not.toHaveBeenCalled();
});

it('deletes an unreferenced connection after confirmation', async () => {
  loadList([passed]);
  vi.mocked(connectionReferences).mockResolvedValue(noReferences);
  vi.mocked(deleteConnection).mockResolvedValue(undefined);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  await openDeleteDialog(passed);
  expect(screen.getByText(/当前没有数据集、绑定、路由、区服或环境引用/)).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '确认删除' }));
  await waitFor(() => expect(deleteConnection).toHaveBeenCalledWith(passed));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(listConnections).toHaveBeenCalledTimes(2);
});

it('keeps the dialog open and surfaces the server reason when deletion is rejected', async () => {
  loadList([passed]);
  vi.mocked(connectionReferences).mockResolvedValue(noReferences);
  vi.mocked(deleteConnection).mockRejectedValue(new Error('连接仍被引用，无法删除（数据集绑定 1）'));
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  await openDeleteDialog(passed);
  fireEvent.click(screen.getByRole('button', { name: '确认删除' }));
  await screen.findByText('连接仍被引用，无法删除（数据集绑定 1）');
  expect(screen.getByRole('dialog')).toBeTruthy();
  expect(listConnections).toHaveBeenCalledTimes(1);
});

it('closes the delete dialog when a refresh removes the connection', async () => {
  loadList([passed]);
  vi.mocked(connectionReferences).mockResolvedValue(noReferences);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  await openDeleteDialog(passed);
  vi.mocked(listConnections).mockResolvedValue([]);
  fireEvent.click(screen.getByRole('button', { name: '刷新数据连接' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
});

it('closes the delete dialog with the Escape key', async () => {
  loadList([passed]);
  vi.mocked(connectionReferences).mockResolvedValue(noReferences);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  await openDeleteDialog(passed);
  fireEvent.keyDown(window, { key: 'Escape' });
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(deleteConnection).not.toHaveBeenCalled();
});

it('rechecks references and re-enables deletion after the blocker clears', async () => {
  loadList([passed]);
  vi.mocked(connectionReferences)
    .mockResolvedValueOnce({ datasets: 0, bindings: 1, routes: 0, zones: 0, environments: 0 })
    .mockResolvedValue(noReferences);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  await openDeleteDialog(passed);
  expect(screen.getByText('数据集绑定 1 项')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '重新检查引用' }));
  await screen.findByText(/当前没有数据集、绑定、路由、区服或环境引用/);
  expect(screen.getByRole('button', { name: '确认删除' })).toBeTruthy();
});

it('copies non-secret configuration into a fresh draft that requires a new password', async () => {
  loadList([passed]);
  vi.mocked(saveConnection).mockResolvedValue({ ...passed, id: 9, name: '玩家主库 副本' });
  vi.mocked(testConnection).mockResolvedValue({
    verification: 'ENDPOINT',
    success: true,
    message: '连接正常',
    serverVersion: '8',
    extensionReady: true,
    latencyMs: 12,
  });
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.click(screen.getByRole('button', { name: '复制 玩家主库' }));
  await screen.findByText('复制连接');
  expect(screen.getByText(/已复制「玩家主库」的非秘密配置/)).toBeTruthy();
  const name = screen.getByLabelText('连接名称') as HTMLInputElement;
  expect(name.value).toBe('玩家主库 副本');
  expect((screen.getByLabelText('连接密码', { exact: false }) as HTMLInputElement).value).toBe('');
  expect(screen.getByLabelText('连接密码', { exact: false }).hasAttribute('required')).toBe(true);
  fireEvent.change(screen.getByLabelText('连接密码', { exact: false }), { target: { value: 'new-secret' } });
  fireEvent.click(screen.getByRole('button', { name: '保存并验证' }));
  await waitFor(() => expect(saveConnection).toHaveBeenCalledTimes(1));
  const [payload, id] = vi.mocked(saveConnection).mock.calls[0];
  expect(id).toBeUndefined();
  expect(payload.name).toBe('玩家主库 副本');
  expect(payload.password).toBe('new-secret');
  expect(payload.version).toBe(0);
  expect(payload.settings).toEqual(passed.settings);
  expect(Object.keys(payload)).not.toContain('passwordConfigured');
  expect(Object.keys(payload)).not.toContain('lastTestedAt');
  expect(Object.keys(payload)).not.toContain('id');
  await waitFor(() => expect(testConnection).toHaveBeenCalledWith(9));
});

it('rotates credentials through the verify-first dialog and refreshes on success', async () => {
  loadList([passed]);
  const rotated = { ...passed, version: 4, lastTestSuccess: true };
  vi.mocked(rotateConnectionCredentials).mockResolvedValue(rotated);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.click(screen.getByRole('button', { name: '轮换凭据 玩家主库' }));
  await screen.findByRole('dialog');
  expect(screen.getByText(/新密码会先用真实读取验证/)).toBeTruthy();
  const submit = screen.getByRole('button', { name: '验证并轮换' }) as HTMLButtonElement;
  expect(submit.disabled).toBe(true);
  fireEvent.change(screen.getByLabelText('新密码'), { target: { value: 'fresh-secret' } });
  fireEvent.change(screen.getByLabelText('确认新密码'), { target: { value: 'fresh-secret' } });
  fireEvent.click(submit);
  await waitFor(() => expect(rotateConnectionCredentials).toHaveBeenCalledTimes(1));
  expect(rotateConnectionCredentials).toHaveBeenCalledWith(passed, 'fresh-secret');
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(listConnections).toHaveBeenCalledTimes(2);
});

it('keeps the rotate dialog open with the server reason when the new password fails verification', async () => {
  loadList([passed]);
  vi.mocked(rotateConnectionCredentials).mockRejectedValue(new Error('新凭据验证失败，已保留原凭据'));
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.click(screen.getByRole('button', { name: '轮换凭据 玩家主库' }));
  await screen.findByRole('dialog');
  fireEvent.change(screen.getByLabelText('新密码'), { target: { value: 'bad-secret' } });
  fireEvent.change(screen.getByLabelText('确认新密码'), { target: { value: 'bad-secret' } });
  fireEvent.click(screen.getByRole('button', { name: '验证并轮换' }));
  await screen.findByText('新凭据验证失败，已保留原凭据');
  expect(screen.getByRole('dialog')).toBeTruthy();
  expect(listConnections).toHaveBeenCalledTimes(1);
});

it('blocks submission when the confirmation password does not match', async () => {
  loadList([passed]);
  render(<ConnectionsPanel />);
  await screen.findByText('玩家主库');
  fireEvent.click(screen.getByRole('button', { name: '轮换凭据 玩家主库' }));
  await screen.findByRole('dialog');
  fireEvent.change(screen.getByLabelText('新密码'), { target: { value: 'a-secret' } });
  fireEvent.change(screen.getByLabelText('确认新密码'), { target: { value: 'other-secret' } });
  expect(screen.getByText('两次输入的新密码不一致。')).toBeTruthy();
  expect((screen.getByRole('button', { name: '验证并轮换' }) as HTMLButtonElement).disabled).toBe(true);
  expect(rotateConnectionCredentials).not.toHaveBeenCalled();
});

it('offers no credential rotation for HTTP API connections', async () => {
  loadList([httpConfigOnly]);
  render(<ConnectionsPanel />);
  await screen.findByText('在线玩家 API');
  expect(screen.queryByRole('button', { name: '轮换凭据 在线玩家 API' })).toBeNull();
});
