import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { SourceInspector } from './SourceInspector';
import * as api from '../api';
import type { Connection, ReadResult } from '../types';
vi.mock('../api', () => ({
  connectionHistory: vi.fn(),
  connectionMetadataDiff: vi.fn(),
  connectionCertificate: vi.fn(),
  listObjects: vi.fn(),
  objectFields: vi.fn(),
  previewObject: vi.fn(),
}));
vi.mock('../datasets/DatasetFromObject', () => ({ DatasetFromObject: () => <div>数据映射</div> }));
const source = { id: 1, name: 'Players', settings: { databaseType: 'MYSQL' } } as Connection;
const result: ReadResult = {
  fields: [{ name: 'name', type: 'STRING', nullable: true }],
  rows: [{ name: 'STALE_ROW' }],
  truncated: false,
  completeness: 'COMPLETE',
  elapsedMs: 1,
};
beforeEach(() => {
  vi.mocked(api.listObjects).mockResolvedValue([{ namespace: 'game', name: 'players', kind: 'TABLE' }]);
  vi.mocked(api.objectFields).mockResolvedValue(result.fields);
  vi.mocked(api.connectionHistory).mockResolvedValue([]);
  vi.mocked(api.connectionMetadataDiff).mockResolvedValue({ bindings: [] });
  vi.mocked(api.connectionCertificate).mockResolvedValue({
    supported: false,
    status: 'NOT_APPLICABLE',
    subject: null,
    issuer: null,
    notBefore: null,
    notAfter: null,
    daysRemaining: null,
    message: '该连接未启用 TLS，无需证书检查',
  });
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

it('allows deselecting every field and never renders an in-flight result after selection changes', async () => {
  let finish!: (value: ReadResult) => void;
  vi.mocked(api.previewObject).mockReturnValue(
    new Promise((resolve) => {
      finish = resolve;
    }),
  );
  render(<SourceInspector source={source} onClose={() => {}} />);
  await screen.findByRole('option', { name: 'game / players' });
  fireEvent.change(screen.getByRole('combobox', { name: '选择数据对象' }), { target: { value: 'game/players' } });
  const checkbox = await screen.findByRole('checkbox', { name: /name\s*STRING/ });
  fireEvent.click(screen.getByRole('button', { name: '预览 20 行' }));
  await waitFor(() => expect(api.previewObject).toHaveBeenCalledTimes(1));
  fireEvent.click(checkbox);
  await act(async () => finish(result));
  expect(screen.queryByText('STALE_ROW')).toBeNull();
  expect((screen.getByRole('button', { name: '预览 20 行' }) as HTMLButtonElement).disabled).toBe(true);
});

it('shows the config version of each persisted check so stale-config results stay identifiable', async () => {
  vi.mocked(api.connectionHistory).mockResolvedValue([
    {
      id: 2,
      verification: 'ENDPOINT',
      success: true,
      message: '资源读取验证通过',
      latencyMs: 42,
      checkedAt: '2026-09-19T10:00:00Z',
      configVersion: 3,
    },
    {
      id: 1,
      verification: 'ENDPOINT',
      success: false,
      message: '连接被拒绝',
      latencyMs: 7,
      checkedAt: '2026-09-18T10:00:00Z',
      configVersion: 2,
    },
  ]);
  render(<SourceInspector source={source} onClose={() => {}} />);
  await screen.findByText('资源读取验证通过');
  expect(screen.getByText('配置 v3')).toBeTruthy();
  expect(screen.getByText('配置 v2')).toBeTruthy();
  expect(screen.getByText('失败')).toBeTruthy();
  expect(screen.getByText('通过')).toBeTruthy();
  expect(screen.getAllByTitle('该检查结果对应的连接配置版本')).toHaveLength(2);
});

it('runs the metadata sync check on demand and renders drift per binding', async () => {
  vi.mocked(api.connectionMetadataDiff).mockResolvedValue({
    bindings: [
      {
        bindingId: 11,
        bindingName: '玩家绑定',
        datasetName: '玩家目录',
        namespace: '',
        object: 'players',
        status: 'DRIFTED',
        message: '绑定引用的字段与当前源不一致，相关查询可能失败',
        differences: [
          {
            kind: 'MISSING_IN_SOURCE',
            logical: 'balance',
            physical: 'balance',
            expectedType: 'DECIMAL',
            actualType: null,
          },
          {
            kind: 'UNMAPPED_SOURCE_FIELD',
            logical: null,
            physical: 'level',
            expectedType: null,
            actualType: 'INTEGER',
          },
        ],
      },
      {
        bindingId: 12,
        bindingName: '订单绑定',
        datasetName: '订单',
        namespace: '',
        object: 'orders',
        status: 'OK',
        message: null,
        differences: [],
      },
    ],
  });
  render(<SourceInspector source={source} onClose={() => {}} />);
  // the check never runs on its own: only after the explicit button click
  await screen.findByRole('option', { name: 'game / players' });
  expect(api.connectionMetadataDiff).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '检查元数据差异' }));
  await screen.findByText('玩家绑定');
  expect(api.connectionMetadataDiff).toHaveBeenCalledWith(1);
  expect(screen.getByText('存在差异')).toBeTruthy();
  expect(screen.getByText(/字段已从源中消失：balance → balance/)).toBeTruthy();
  expect(screen.getByText(/源新增未映射字段：level/)).toBeTruthy();
  expect(screen.getByText('绑定字段与当前源完全一致。')).toBeTruthy();
});

it('shows an explicit empty state when no enabled bindings use the connection', async () => {
  vi.mocked(api.connectionMetadataDiff).mockResolvedValue({ bindings: [] });
  render(<SourceInspector source={source} onClose={() => {}} />);
  fireEvent.click(screen.getByRole('button', { name: '检查元数据差异' }));
  await screen.findByText('当前没有启用的数据集绑定使用此连接，无需对比。');
});

it('runs the certificate check on demand and highlights expiring certificates', async () => {
  vi.mocked(api.connectionCertificate).mockResolvedValue({
    supported: true,
    status: 'EXPIRING_SOON',
    subject: 'CN=game-db',
    issuer: 'CN=internal-ca',
    notBefore: '2026-01-01',
    notAfter: '2026-10-01',
    daysRemaining: 12,
    message: null,
  });
  render(<SourceInspector source={source} onClose={() => {}} />);
  await screen.findByRole('option', { name: 'game / players' });
  expect(api.connectionCertificate).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '检查证书' }));
  await screen.findByText('即将到期');
  expect(api.connectionCertificate).toHaveBeenCalledWith(1);
  expect(screen.getByText('剩余 12 天')).toBeTruthy();
  expect(screen.getByText('有效期：2026-01-01 至 2026-10-01')).toBeTruthy();
  expect(screen.getByText('主题：CN=game-db')).toBeTruthy();
});

it('renders unsupported and not-applicable certificate states without alarm', async () => {
  vi.mocked(api.connectionCertificate).mockResolvedValue({
    supported: false,
    status: 'UNSUPPORTED',
    subject: null,
    issuer: null,
    notBefore: null,
    notAfter: null,
    daysRemaining: null,
    message: '该数据库协议在完成自身握手后才升级 TLS，暂不支持直连证书检查',
  });
  render(<SourceInspector source={source} onClose={() => {}} />);
  fireEvent.click(screen.getByRole('button', { name: '检查证书' }));
  await screen.findByText('暂不支持');
  expect(screen.getByText('该数据库协议在完成自身握手后才升级 TLS，暂不支持直连证书检查')).toBeTruthy();
  expect(screen.queryByText(/剩余/)).toBeNull();
});
