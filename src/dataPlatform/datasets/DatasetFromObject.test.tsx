import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { DatasetFromObject } from './DatasetFromObject';
import {
  createDataset,
  listDatasets,
  parseOpenApiDocument,
  previewOpenApiImport,
  saveBinding,
  submitOpenApiImport,
} from '../api';
import type { Connection, DataField } from '../types';

vi.mock('../../scope', () => ({ useScope: () => ({ gameId: 1 }) }));
vi.mock('../../notifications', () => ({ useNotice: () => ({ success: vi.fn() }) }));
vi.mock('../api', () => ({
  createDataset: vi.fn(),
  listDatasets: vi.fn(),
  saveBinding: vi.fn(),
  parseOpenApiDocument: vi.fn(),
  previewOpenApiImport: vi.fn(),
  submitOpenApiImport: vi.fn(),
}));
const fields: DataField[] = [{ name: 'name', type: 'STRING', nullable: true }];
const source = { id: 1, name: 'Players', settings: { databaseType: 'MYSQL' } } as Connection;
const httpSource = { id: 2, name: 'OpenAPI', configVersion: 6, settings: { databaseType: 'HTTP_JSON' } } as Connection;
const documentBlob = () => new File(['{"openapi":"3.0.3"}'], 'openapi.json', { type: 'application/json' });

const parsedOperations = {
  status: 'OK',
  documentSha256: 'abc',
  documentBytes: 21,
  operations: [
    { operationKey: 'GET /players/{id}', operationId: 'getPlayer', method: 'GET', selectable: true },
    { operationKey: 'GET /players', operationId: 'listPlayers', method: 'GET', selectable: true },
  ],
  errors: null,
};

const previewResult = {
  status: 'OK',
  documentSha256: 'abc',
  operation: { operationMethod: 'GET', operationDigest: 'd', operationIdPresent: true },
  mappingCandidates: [
    { physical: 'name', logical: 'name', valueType: 'STRING', nullable: true, enumValues: null, enumValueCount: null },
  ],
  paginationHints: null,
  missing: null,
};

const existingDataset = { id: 4, gameId: 1, name: '玩家', key: 'players', fields, version: 0 };

async function chooseOperation(operation = 'GET /players') {
  fireEvent.change(screen.getByLabelText(/OpenAPI 文档/), { target: { files: [documentBlob()] } });
  // parse 调用是同步的，改为等待候选下拉真实渲染，避免选择时序竞态。
  await screen.findByLabelText(/候选操作/);
  fireEvent.change(screen.getByLabelText(/候选操作/), { target: { value: operation } });
  if (operation.includes('{id}')) fireEvent.change(screen.getByLabelText(/路径参数 id/), { target: { value: 'one' } });
}

function renderHttpImport(objectName = '/players') {
  vi.mocked(listDatasets).mockResolvedValue([existingDataset]);
  render(
    <DatasetFromObject
      source={httpSource}
      object={{ namespace: '', name: objectName, kind: 'OBJECT' }}
      fields={fields}
      allFields={fields}
    />,
  );
}

beforeEach(() => {
  vi.mocked(listDatasets).mockResolvedValue([]);
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

it('retries only the binding after a partial create and preserves the dataset identity', async () => {
  vi.mocked(createDataset).mockResolvedValue({ id: 7, gameId: 1, name: '玩家', key: 'players', fields, version: 0 });
  vi.mocked(saveBinding)
    .mockRejectedValueOnce(new Error('映射校验失败'))
    .mockResolvedValueOnce({ id: 8 } as never);
  render(
    <DatasetFromObject
      source={source}
      object={{ namespace: 'game', name: 'players', kind: 'TABLE' }}
      fields={fields}
      allFields={fields}
    />,
  );
  fireEvent.change(screen.getByLabelText('数据集名称'), { target: { value: '玩家' } });
  fireEvent.change(screen.getByLabelText(/数据集标识/), { target: { value: 'players' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('映射校验失败');
  fireEvent.click(screen.getByRole('button', { name: '继续保存绑定' }));
  await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(2));
  expect(createDataset).toHaveBeenCalledTimes(1);
  expect(vi.mocked(saveBinding).mock.calls[1][0].datasetId).toBe(7);
});

/** WIZARD-01：上传即 parse，候选 operation 可选择并带出操作标识与模板参数。 */
it('parses the uploaded document and offers selectable candidate operations', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  render(
    <DatasetFromObject
      source={httpSource}
      object={{ namespace: '', name: '/players', kind: 'OBJECT' }}
      fields={fields}
      allFields={fields}
    />,
  );
  fireEvent.change(screen.getByLabelText(/OpenAPI 文档/), { target: { files: [documentBlob()] } });
  await waitFor(() => expect(parseOpenApiDocument).toHaveBeenCalledTimes(1));
  await screen.findByText(/个候选 GET 操作/);
  // 选择模板候选：操作键与操作标识自动填入，模板 path 参数输入出现。
  fireEvent.change(screen.getByLabelText(/候选操作/), { target: { value: 'GET /players/{id}' } });
  // 带 hint 的 label 文本含提示语，用部分匹配定位。
  expect((screen.getByLabelText(/操作键/) as HTMLInputElement).value).toBe('GET /players/{id}');
  expect((screen.getByLabelText('操作标识（可选）') as HTMLInputElement).value).toBe('getPlayer');
  expect(screen.getByLabelText(/路径参数 id/)).toBeTruthy();
});

/** WIZARD-01：preview 以 pathParamValues 调用并展示候选映射，供人工确认。 */
it('previews candidates with the filled path parameter', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  vi.mocked(previewOpenApiImport).mockResolvedValue(previewResult as never);
  render(
    <DatasetFromObject
      source={httpSource}
      object={{ namespace: '', name: '/players/one', kind: 'OBJECT' }}
      fields={fields}
      allFields={fields}
    />,
  );
  fireEvent.change(screen.getByLabelText(/OpenAPI 文档/), { target: { files: [documentBlob()] } });
  await waitFor(() => expect(parseOpenApiDocument).toHaveBeenCalledTimes(1));
  fireEvent.change(screen.getByLabelText(/候选操作/), { target: { value: 'GET /players/{id}' } });
  // 模板参数未填 → 预览按钮禁用；填写后可预览。
  expect((screen.getByRole('button', { name: '预览候选映射' }) as HTMLButtonElement).disabled).toBe(true);
  fireEvent.change(screen.getByLabelText(/路径参数 id/), { target: { value: 'one' } });
  fireEvent.click(screen.getByTestId('openapi-preview'));
  await waitFor(() => expect(previewOpenApiImport).toHaveBeenCalledTimes(1));
  expect(vi.mocked(previewOpenApiImport).mock.calls[0][0].pathParamValues).toEqual({ id: 'one' });
  await screen.findByText('候选映射（保存时服务端重新解析并重算候选）');
});

/** WIZARD-01：模板参数未完成时提交被拦截，不回退普通 createDataset/saveBinding。 */
it('blocks submit while a template parameter is missing and never falls back', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  render(
    <DatasetFromObject
      source={httpSource}
      object={{ namespace: '', name: '/players/one', kind: 'OBJECT' }}
      fields={fields}
      allFields={fields}
    />,
  );
  fireEvent.change(screen.getByLabelText(/OpenAPI 文档/), { target: { files: [documentBlob()] } });
  await waitFor(() => expect(parseOpenApiDocument).toHaveBeenCalledTimes(1));
  fireEvent.change(screen.getByLabelText(/候选操作/), { target: { value: 'GET /players/{id}' } });
  fireEvent.change(screen.getByLabelText('数据集名称'), { target: { value: '玩家' } });
  fireEvent.change(screen.getByLabelText(/数据集标识/), { target: { value: 'players' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 文档上传、候选操作选择、模板参数与映射确认');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
  // 导入模式保持：文档、操作键与模板参数输入仍在。
  expect((screen.getByLabelText(/操作键/) as HTMLInputElement).value).toBe('GET /players/{id}');
  expect(screen.getByLabelText(/路径参数 id/)).toBeTruthy();
});

/**
 * WIZARD-01 红灯：选好 operation 与路径参数后直接保存，不得进入 submit。
 * 修复前本断言失败（submitOpenApiImport 被调用）。
 */
it('does not submit an import before a successful preview and confirmation', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  renderHttpImport('/players/one');
  await chooseOperation('GET /players/{id}');
  fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
});

it('fills the existing mapping draft from a successful preview and requires confirmation', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  vi.mocked(previewOpenApiImport).mockResolvedValue(previewResult as never);
  renderHttpImport();
  await chooseOperation();
  fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
  fireEvent.click(screen.getByTestId('openapi-preview'));
  await waitFor(() => expect(previewOpenApiImport).toHaveBeenCalledTimes(1));
  expect((screen.getByLabelText(/name 的来源字段/) as HTMLSelectElement).value).toBe('name');
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
});

async function previewAndSave(result: unknown, notice: string | null) {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  vi.mocked(previewOpenApiImport).mockResolvedValue(result as never);
  renderHttpImport();
  await chooseOperation();
  fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
  fireEvent.click(screen.getByTestId('openapi-preview'));
  if (notice) {
    await screen.findByRole('alert');
    expect(screen.getByRole('alert').textContent).toBe(notice);
  } else {
    fireEvent.click(await screen.findByRole('button', { name: '确认候选映射' }));
    await screen.findByText('映射已人工确认');
  }
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
}

it('does not submit after a failed preview', async () => {
  await previewAndSave(
    { ...previewResult, status: 'FAILED', mappingCandidates: [] },
    '预览失败，请修正文档或操作后重新预览',
  );
});

it('does not submit when preview reports a candidate gap', async () => {
  await previewAndSave(
    { ...previewResult, missing: [{ code: 'MAPPING_INCOMPLETE', message: '缺少 id' }] },
    '预览存在缺口，请按候选提示修正后再提交',
  );
});

it('does not submit when preview returns no candidates', async () => {
  await previewAndSave({ ...previewResult, mappingCandidates: [] }, '预览没有可确认的候选映射');
});

it('does not submit when the mapping is edited after confirmation', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  vi.mocked(previewOpenApiImport).mockResolvedValue(previewResult as never);
  renderHttpImport();
  await chooseOperation();
  fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
  fireEvent.click(screen.getByTestId('openapi-preview'));
  fireEvent.click(await screen.findByRole('button', { name: '确认候选映射' }));
  await screen.findByText('映射已人工确认');
  fireEvent.change(screen.getByLabelText(/name 的来源字段/), { target: { value: '' } });
  expect(screen.queryByText('映射已人工确认')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
});

/**
 * WIZARD-01 竞态红灯：preview 请求在途时修改 path 参数，旧响应返回后
 * 不得把旧候选/旧输入写回当前表单，也不得允许确认或提交。
 */
it('discards a stale preview response when the path parameter changed meanwhile', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  let releasePreview: (value: unknown) => void = () => {};
  vi.mocked(previewOpenApiImport).mockImplementation(
    () =>
      new Promise((resolve) => {
        releasePreview = resolve as (value: unknown) => void;
      }) as never,
  );
  renderHttpImport('/players/one');
  await chooseOperation('GET /players/{id}');
  fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
  fireEvent.click(screen.getByTestId('openapi-preview'));
  await waitFor(() => expect(previewOpenApiImport).toHaveBeenCalledTimes(1));
  // 请求在途时修改输入：patch 必须使确认失效并清掉旧候选面。
  fireEvent.change(screen.getByLabelText(/路径参数 id/), { target: { value: 'two' } });
  releasePreview(previewResult);
  await waitFor(() => expect(screen.queryByTestId('openapi-preview')).toBeTruthy());
  // 旧响应不得写回旧候选表格，也不得出现可确认按钮或确认状态。
  expect(screen.queryByText('候选映射（保存时服务端重新解析并重算候选）')).toBeNull();
  expect(screen.queryByRole('button', { name: '确认候选映射' })).toBeNull();
  expect(screen.queryByText('映射已人工确认')).toBeNull();
  // 当前输入保持用户修改后的值。
  expect((screen.getByLabelText(/路径参数 id/) as HTMLInputElement).value).toBe('two');
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
});

/** WIZARD-01 竞态红灯：连续两次 preview（真实双击竞态），旧响应晚到必须被丢弃。 */
it('discards the older response when two previews resolve out of order', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  const resolvers: ((value: unknown) => void)[] = [];
  vi.mocked(previewOpenApiImport).mockImplementation(
    () =>
      new Promise((resolve) => {
        resolvers.push(resolve as (value: unknown) => void);
      }) as never,
  );
  renderHttpImport('/players/one');
  await chooseOperation('GET /players/{id}');
  fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
  // 模拟真实双击竞态：两次同步派发都不经过 act 刷新，React 未及禁用按钮，
  // 两个 preview 请求同时在途（A 先发出，B 后发出）。
  const previewButton = screen.getByTestId('openapi-preview');
  previewButton.dispatchEvent(new MouseEvent('click', { bubbles: true }));
  previewButton.dispatchEvent(new MouseEvent('click', { bubbles: true }));
  await waitFor(() => expect(previewOpenApiImport).toHaveBeenCalledTimes(2));
  expect(vi.mocked(previewOpenApiImport).mock.calls[0][0].pathParamValues).toEqual({ id: 'one' });
  expect(vi.mocked(previewOpenApiImport).mock.calls[1][0].pathParamValues).toEqual({ id: 'one' });
  // 逆序释放：B 先返回（physical=name），A 后返回（physical=oldName，旧响应）。
  resolvers[1](previewResult);
  await screen.findByText('候选映射（保存时服务端重新解析并重算候选）');
  await waitFor(() => expect(screen.getByRole('cell', { name: 'name' })).toBeTruthy());
  resolvers[0]({
    ...previewResult,
    mappingCandidates: [
      {
        physical: 'oldName',
        logical: 'name',
        valueType: 'STRING',
        nullable: true,
        enumValues: null,
        enumValueCount: null,
      },
    ],
  });
  // 旧响应 A 晚到：其候选不得覆盖 B 的候选，也不得出现确认状态。
  await waitFor(() => expect(previewOpenApiImport).toHaveBeenCalledTimes(2));
  expect(screen.queryByRole('cell', { name: 'oldName' })).toBeNull();
  expect(screen.getByRole('cell', { name: 'name' })).toBeTruthy();
  expect(screen.queryByText('映射已人工确认')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
  expect(submitOpenApiImport).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
});

/** WIZARD-01：提交体显式携带 configVersion 与 pathParamValues；失败保持导入模式。 */
it('submits once after preview and confirmation, and retries after a failed submit', async () => {
  vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
  vi.mocked(previewOpenApiImport).mockResolvedValue(previewResult as never);
  vi.mocked(submitOpenApiImport)
    .mockRejectedValueOnce(new Error('OPENAPI_OPERATION_OBJECT_MISMATCH traceId=t1'))
    .mockResolvedValueOnce({ id: 9 } as never);
  renderHttpImport('/players/one');
  await chooseOperation('GET /players/{id}');
  fireEvent.click(screen.getByTestId('openapi-preview'));
  fireEvent.click(await screen.findByRole('button', { name: '确认候选映射' }));
  await screen.findByText('映射已人工确认');
  fireEvent.change(screen.getByLabelText('数据集名称'), { target: { value: '玩家' } });
  fireEvent.change(screen.getByLabelText(/数据集标识/), { target: { value: 'players' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText(/OPENAPI_OPERATION_OBJECT_MISMATCH/);
  expect(submitOpenApiImport).toHaveBeenCalledTimes(1);
  expect(createDataset).not.toHaveBeenCalled();
  expect(saveBinding).not.toHaveBeenCalled();
  expect((screen.getByLabelText(/操作键/) as HTMLInputElement).value).toBe('GET /players/{id}');
  fireEvent.click(screen.getByTestId('openapi-preview'));
  fireEvent.click(await screen.findByRole('button', { name: '确认候选映射' }));
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await waitFor(() => expect(submitOpenApiImport).toHaveBeenCalledTimes(2));
  const input = vi.mocked(submitOpenApiImport).mock.calls[1][0];
  expect(input.pathParamValues).toEqual({ id: 'one' });
  expect(input.dataSourceConfigVersion).toBe(6);
  expect(input.datasetMode).toBe('CREATE_NEW');
  expect(previewOpenApiImport).toHaveBeenCalledTimes(2);
});

/** 受控 preview 请求：在 act 中精确释放成功/失败回调，不依赖 sleep 或 waitFor 兜底。 */
function deferPreview() {
  let resolve!: (value: unknown) => void;
  let reject!: (reason: Error) => void;
  const promise = new Promise<unknown>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

/**
 * WIZARD-01 忙态恢复反例（R5）：A 在途时修改 path 使输入失效，A 成功/失败返回均不得
 * 污染当前输入/候选/确认/错误，预览按钮必须恢复可用；当前输入（id=two）可正常重新
 * 预览，确认后恰一次提交且载荷正确，确认前零提交。修复前残余：按钮保持 disabled。
 */
it.each(['resolve', 'reject'] as const)(
  'releases preview busy after input invalidation and a stale %s, then re-previews with the current input',
  async (outcome) => {
    vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
    const old = deferPreview();
    vi.mocked(previewOpenApiImport).mockImplementationOnce(() => old.promise as never);
    renderHttpImport('/players/two');
    await chooseOperation('GET /players/{id}');
    fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
    fireEvent.click(screen.getByTestId('openapi-preview'));
    expect(previewOpenApiImport).toHaveBeenCalledTimes(1);
    expect((screen.getByTestId('openapi-preview') as HTMLButtonElement).disabled).toBe(true);
    // A 在途时修改输入：失效同步释放忙态，过期请求不再拥有预览面。
    fireEvent.change(screen.getByLabelText(/路径参数 id/), { target: { value: 'two' } });
    await act(async () => {
      if (outcome === 'resolve') old.resolve(previewResult);
      else old.reject(new Error('stale-preview-failure'));
      await old.promise.then(
        () => undefined,
        () => undefined,
      );
    });
    expect((screen.getByLabelText(/路径参数 id/) as HTMLInputElement).value).toBe('two');
    expect(screen.queryByText('候选映射（保存时服务端重新解析并重算候选）')).toBeNull();
    expect(screen.queryByText('stale-preview-failure')).toBeNull();
    expect(screen.queryByText('映射已人工确认')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await screen.findByText('请先完成 OpenAPI 预览并人工确认映射后再保存');
    expect(submitOpenApiImport).not.toHaveBeenCalled();
    expect(createDataset).not.toHaveBeenCalled();
    expect(saveBinding).not.toHaveBeenCalled();
    // 失效后当前合法输入可再次预览（修复前此处按钮保持 disabled）。
    expect((screen.getByTestId('openapi-preview') as HTMLButtonElement).disabled).toBe(false);
    vi.mocked(previewOpenApiImport).mockResolvedValueOnce(previewResult as never);
    fireEvent.click(screen.getByTestId('openapi-preview'));
    await screen.findByRole('button', { name: '确认候选映射' });
    expect(previewOpenApiImport).toHaveBeenCalledTimes(2);
    expect(vi.mocked(previewOpenApiImport).mock.calls[1][0].pathParamValues).toEqual({ id: 'two' });
    // 有效新 preview 返回后才允许确认；确认后保存恰一次 submit 且载荷为当前输入。
    fireEvent.click(screen.getByRole('button', { name: '确认候选映射' }));
    await screen.findByText('映射已人工确认');
    vi.mocked(submitOpenApiImport).mockResolvedValueOnce({ id: 9 } as never);
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await waitFor(() => expect(submitOpenApiImport).toHaveBeenCalledTimes(1));
    const submitted = vi.mocked(submitOpenApiImport).mock.calls[0][0];
    expect(submitted.pathParamValues).toEqual({ id: 'two' });
    expect(submitted.dataSourceConfigVersion).toBe(6);
    expect(createDataset).not.toHaveBeenCalled();
    expect(saveBinding).not.toHaveBeenCalled();
  },
);

/**
 * WIZARD-01 忙态归属对照（R5）：A 在途→改输入→正常按钮发出 B→A 才完成。A 的成功/失败
 * （含 finally）不得解锁 B，也不得污染 B 的候选/错误/确认态；B 完成后才解锁且候选属于 B。
 */
it.each(['resolve', 'reject'] as const)(
  'keeps the newer preview busy when the stale request %s late and unlocks only after it resolves',
  async (outcome) => {
    vi.mocked(parseOpenApiDocument).mockResolvedValue(parsedOperations as never);
    const requests: ReturnType<typeof deferPreview>[] = [];
    vi.mocked(previewOpenApiImport).mockImplementation(() => {
      const request = deferPreview();
      requests.push(request);
      return request.promise as never;
    });
    renderHttpImport('/players/two');
    await chooseOperation('GET /players/{id}');
    fireEvent.change(screen.getByLabelText('业务数据集'), { target: { value: '4' } });
    fireEvent.click(screen.getByTestId('openapi-preview'));
    expect(requests).toHaveLength(1);
    // 改输入失效 A（释放忙态）后，正常点击按钮发出 B：不经 DOM 强制、双击或重挂载。
    fireEvent.change(screen.getByLabelText(/路径参数 id/), { target: { value: 'two' } });
    fireEvent.click(screen.getByTestId('openapi-preview'));
    expect(previewOpenApiImport).toHaveBeenCalledTimes(2);
    expect(vi.mocked(previewOpenApiImport).mock.calls[1][0].pathParamValues).toEqual({ id: 'two' });
    expect((screen.getByTestId('openapi-preview') as HTMLButtonElement).disabled).toBe(true);
    // 释放 A：成功/失败（含 finally）都不得解锁 B，也不得写入旧候选/旧错误/确认态。
    await act(async () => {
      if (outcome === 'resolve') {
        requests[0].resolve({
          ...previewResult,
          mappingCandidates: [{ ...previewResult.mappingCandidates[0], physical: 'oldName' }],
        });
      } else {
        requests[0].reject(new Error('stale-preview-failure'));
      }
      await requests[0].promise.then(
        () => undefined,
        () => undefined,
      );
    });
    expect((screen.getByTestId('openapi-preview') as HTMLButtonElement).disabled).toBe(true);
    expect(screen.queryByRole('cell', { name: 'oldName' })).toBeNull();
    expect(screen.queryByText('候选映射（保存时服务端重新解析并重算候选）')).toBeNull();
    expect(screen.queryByText('stale-preview-failure')).toBeNull();
    expect(screen.queryByText('映射已人工确认')).toBeNull();
    // 释放 B：解锁，且候选属于 B。
    await act(async () => {
      requests[1].resolve(previewResult);
      await requests[1].promise.then(
        () => undefined,
        () => undefined,
      );
    });
    expect((screen.getByTestId('openapi-preview') as HTMLButtonElement).disabled).toBe(false);
    expect(screen.getByRole('cell', { name: 'name' })).toBeTruthy();
    expect(screen.queryByRole('cell', { name: 'oldName' })).toBeNull();
  },
);
