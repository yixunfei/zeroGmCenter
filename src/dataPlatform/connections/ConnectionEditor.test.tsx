import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { ConnectionEditor } from './ConnectionEditor';
import { saveConnection, testConnection } from '../api';
import type { Connection } from '../types';

vi.mock('../api', () => ({ saveConnection: vi.fn(), testConnection: vi.fn() }));
vi.mock('../../adminApi', () => ({ listAdmin: vi.fn().mockResolvedValue([{ id: 7, name: 'Game API' }]) }));
vi.mock('../../notifications', () => ({ useNotice: () => ({ success: vi.fn(), error: vi.fn() }) }));
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const connection: Connection = {
  id: 1,
  name: 'Players',
  description: '',
  lastTestedAt: null,
  lastTestSuccess: null,
  lastTestError: null,
  enabled: true,
  version: 0,
  passwordConfigured: true,
  settings: {
    databaseType: 'MYSQL',
    host: 'localhost',
    port: 3306,
    databaseName: 'game',
    username: 'reader',
    authDatabase: '',
    tls: true,
    allowPublicKeyRetrieval: false,
    remoteConnectionId: null,
    timeoutSeconds: 10,
  },
};

it('keeps a successful save when the follow-up connection check cannot be reached', async () => {
  const onSaved = vi.fn();
  vi.mocked(saveConnection).mockResolvedValue({ ...connection, version: 1 });
  vi.mocked(testConnection).mockRejectedValue(new Error('network unavailable'));
  render(<ConnectionEditor editing={connection} onSaved={onSaved} onClose={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: '保存并验证' }));
  await waitFor(() => expect(onSaved).toHaveBeenCalledWith(expect.objectContaining({ id: 1, version: 1 })));
  expect(saveConnection).toHaveBeenCalledTimes(1);
});

it('requires fresh credentials after changing the database type', () => {
  render(<ConnectionEditor editing={connection} onSaved={vi.fn()} onClose={vi.fn()} />);
  expect(screen.getByLabelText('替换密码', { exact: false }).hasAttribute('required')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: /MongoDB/ }));
  expect(screen.getByLabelText('连接密码', { exact: false }).hasAttribute('required')).toBe(true);
});

it('copies an HTTP connection without secrets and without a password field', async () => {
  const source: Connection = {
    ...connection,
    name: '在线玩家 API',
    settings: { ...connection.settings, databaseType: 'HTTP_JSON', remoteConnectionId: 7 },
  };
  vi.mocked(saveConnection).mockResolvedValue({ ...source, id: 2, name: '在线玩家 API 副本' });
  vi.mocked(testConnection).mockResolvedValue({
    verification: 'CONFIGURATION_ONLY',
    success: true,
    message: '配置已验证，待资源预览',
    serverVersion: '',
    extensionReady: false,
    latencyMs: 5,
  });
  const onSaved = vi.fn();
  render(<ConnectionEditor copyFrom={source} onSaved={onSaved} onClose={vi.fn()} />);
  expect(screen.getByText('复制连接')).toBeTruthy();
  expect((screen.getByLabelText('连接名称') as HTMLInputElement).value).toBe('在线玩家 API 副本');
  expect(screen.queryByLabelText('连接密码', { exact: false })).toBeNull();
  await screen.findByText('Game API');
  fireEvent.click(screen.getByRole('button', { name: '保存并验证' }));
  await waitFor(() => expect(onSaved).toHaveBeenCalledTimes(1));
  const [payload, id] = vi.mocked(saveConnection).mock.calls[0];
  expect(id).toBeUndefined();
  expect(payload.password).toBe('');
  expect(payload.settings.remoteConnectionId).toBe(7);
  expect(payload.version).toBe(0);
});
