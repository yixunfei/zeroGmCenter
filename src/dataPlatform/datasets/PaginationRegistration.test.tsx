import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DatasetFromObject } from './DatasetFromObject';
import { BindingList } from './BindingList';
import { createDataset, deleteBinding, listDatasets, saveBinding } from '../api';
import type { Binding, Connection, DataField, Route } from '../types';

vi.mock('../../scope', () => ({ useScope: () => ({ gameId: 1 }) }));
vi.mock('../../notifications', () => ({
  useNotice: () => ({ success: vi.fn(), error: vi.fn() }),
}));
vi.mock('../api', () => ({
  createDataset: vi.fn(),
  listDatasets: vi.fn(),
  listConnections: vi.fn(),
  saveBinding: vi.fn(),
  deleteBinding: vi.fn(),
}));
const fields: DataField[] = [{ name: 'id', type: 'INTEGER', nullable: true }];
const httpSource = { id: 1, name: 'Page API', settings: { databaseType: 'HTTP_JSON' } } as Connection;
const mysqlSource = { id: 2, name: 'MySQL', settings: { databaseType: 'MYSQL' } } as Connection;
beforeEach(() => {
  vi.mocked(listDatasets).mockResolvedValue([]);
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const renderCreate = (source: Connection) =>
  render(
    <DatasetFromObject
      source={source}
      object={{ namespace: 'data.items', name: '/players', kind: 'ENDPOINT' }}
      fields={fields}
      allFields={fields}
    />,
  );

const fillCreateForm = () => {
  fireEvent.change(screen.getByLabelText('数据集名称'), { target: { value: '玩家' } });
  fireEvent.change(screen.getByLabelText(/数据集标识/), { target: { value: 'players' } });
};

it('creates an HTTP binding in preview mode without any protocol payload', async () => {
  vi.mocked(createDataset).mockResolvedValue({ id: 7, gameId: 1, name: '玩家', key: 'players', fields, version: 0 });
  vi.mocked(saveBinding).mockResolvedValue({ id: 8 } as never);
  renderCreate(httpSource);
  fillCreateForm();
  expect((screen.getByRole('radio', { name: /单次响应预览/ }) as HTMLInputElement).checked).toBe(true);
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
  expect(vi.mocked(saveBinding).mock.calls[0][0].httpPagination).toBeNull();
});

it('submits a valid registration with defaults and an optional echo left blank', async () => {
  vi.mocked(createDataset).mockResolvedValue({ id: 7, gameId: 1, name: '玩家', key: 'players', fields, version: 0 });
  vi.mocked(saveBinding).mockResolvedValue({ id: 8 } as never);
  renderCreate(httpSource);
  fillCreateForm();
  fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
  fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
  fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
  const payload = vi.mocked(saveBinding).mock.calls[0][0].httpPagination;
  expect(payload).toBeTruthy();
  expect(payload).toMatchObject({
    itemsField: 'data.items',
    hasNextField: 'data.has_next',
    pageParam: 'page',
    pageSizeParam: 'page_size',
    pageSize: 100,
    maxRequests: 1000,
    maxRows: 100000,
    maxBytes: 100000000,
    maxDurationMs: 600000,
  });
  expect(payload!.pageEchoField).toBeNull();
});

it('blocks invalid submissions and keeps the error visible without calling the API', async () => {
  renderCreate(httpSource);
  fillCreateForm();
  fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
  fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data items' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText(/点路径/);
  expect(saveBinding).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
});

it('shows no registration editor for non-HTTP sources', () => {
  renderCreate(mysqlSource);
  expect(screen.queryByText('HTTP 读取方式')).toBeNull();
  expect(screen.queryByRole('radio', { name: /登记页码分页/ })).toBeNull();
});

it('creates an HTTP binding with an offset registration and an explicit null page protocol', async () => {
  vi.mocked(createDataset).mockResolvedValue({ id: 7, gameId: 1, name: '玩家', key: 'players', fields, version: 0 });
  vi.mocked(saveBinding).mockResolvedValue({ id: 8 } as never);
  renderCreate(httpSource);
  fillCreateForm();
  fireEvent.click(screen.getByRole('radio', { name: /登记 Offset 分页/ }));
  fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
  fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
  const payload = vi.mocked(saveBinding).mock.calls[0][0];
  expect(payload.httpOffsetPagination).toMatchObject({
    itemsField: 'data.items',
    hasNextField: 'data.has_next',
    offsetEchoField: null,
    offsetParam: 'offset',
    limitParam: 'limit',
    limit: 100,
    maxRequests: 1000,
    maxRows: 100000,
    maxBytes: 100000000,
    maxDurationMs: 600000,
  });
  expect(payload.httpPagination).toBeNull();
});

it('blocks an invalid offset registration at creation without any API call', async () => {
  renderCreate(httpSource);
  fillCreateForm();
  fireEvent.click(screen.getByRole('radio', { name: /登记 Offset 分页/ }));
  fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data items' } });
  fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
  await screen.findByText(/点路径/);
  expect(saveBinding).not.toHaveBeenCalled();
  expect(createDataset).not.toHaveBeenCalled();
});

const registered: Binding = {
  id: 8,
  datasetId: 7,
  dataSourceId: 1,
  name: 'Page API / /players',
  namespace: 'data.items',
  object: '/players',
  mapping: [{ logical: 'id', physical: 'id' }],
  fixedFilters: [],
  scopeColumns: [],
  distribution: 'DEDICATED_OBJECT',
  enabled: true,
  version: 3,
  httpPagination: {
    itemsField: 'data.items',
    hasNextField: 'data.has_next',
    pageEchoField: 'data.page',
    pageParam: 'page',
    pageSizeParam: 'page_size',
    pageSize: 100,
    maxRequests: 1000,
    maxRows: 100000,
    maxBytes: 100000000,
    maxDurationMs: 600000,
  },
  httpOffsetPagination: null,
  httpCursorPagination: null,
};
const plain: Binding = { ...registered, id: 9, httpPagination: null };
const mysql: Binding = { ...registered, id: 10, dataSourceId: 2, name: 'MySQL / /players', httpPagination: null };
const noRoutes: Route[] = [];

/** An offset-registered binding; module scope so the cursor↔offset switch cases can share it. */
const offsetBinding: Binding = {
  ...registered,
  id: 11,
  name: 'Offset API / /players',
  httpPagination: null,
  httpOffsetPagination: {
    itemsField: 'data.items',
    hasNextField: 'data.has_next',
    offsetEchoField: 'data.offset',
    offsetParam: 'offset',
    limitParam: 'limit',
    limit: 100,
    maxRequests: 1000,
    maxRows: 100000,
    maxBytes: 100000000,
    maxDurationMs: 600000,
  },
};

/** A cursor-registered binding; module scope so the cursor↔offset switch cases can share it. */
const cursorBinding: Binding = {
  ...registered,
  id: 14,
  name: 'Cursor API / /players',
  httpPagination: null,
  httpOffsetPagination: null,
  httpCursorPagination: {
    itemsField: 'data.items',
    hasNextField: 'data.has_next',
    nextCursorField: 'data.next_cursor',
    cursorParam: 'cursor',
    pageSizeParam: null,
    pageSize: 100,
    maxRequests: 1000,
    maxRows: 100000,
    maxBytes: 100000000,
    maxDurationMs: 600000,
  },
};

const renderList = (bindings: Binding[]) =>
  render(
    <BindingList
      bindings={bindings}
      routes={noRoutes}
      connectionTypes={{ 1: 'HTTP_JSON', 2: 'MYSQL' }}
      refresh={() => {}}
    />,
  );

it('summarizes the read mode of HTTP bindings and hides pagination UI for non-HTTP ones', () => {
  renderList([registered, plain, mysql]);
  expect(screen.getByText('页码分页 · 每页 100 行')).toBeTruthy();
  expect(screen.getByText('单次响应预览')).toBeTruthy();
  expect(screen.getAllByRole('button', { name: '分页登记 Page API / /players' }).length).toBe(2);
  expect(screen.queryByRole('button', { name: '分页登记 MySQL / /players' })).toBeNull();
});

it('echoes the existing registration, preserves every other field and the version on save', async () => {
  vi.mocked(saveBinding).mockResolvedValue({ id: 8 } as never);
  renderList([registered]);
  fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
  const pageSize = screen.getByLabelText(/每页行数/) as HTMLInputElement;
  expect(pageSize.value).toBe('100');
  fireEvent.change(pageSize, { target: { value: '50' } });
  fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
  await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
  const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
  expect(id).toBe(8);
  expect(payload.version).toBe(3);
  expect(payload.httpPagination).toBeTruthy();
  expect(payload.httpPagination!.pageSize).toBe(50);
  // every non-pagination field is preserved verbatim
  expect(payload.mapping).toEqual(registered.mapping);
  expect(payload.namespace).toBe(registered.namespace);
  expect(payload.object).toBe(registered.object);
  expect(payload.name).toBe(registered.name);
  expect(payload.enabled).toBe(true);
});

it('keeps the editor open with inputs and the server error when a save fails', async () => {
  vi.mocked(saveBinding).mockRejectedValue(new Error('绑定已变更或不属于该数据集'));
  renderList([registered]);
  fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
  fireEvent.change(screen.getByLabelText(/每页行数/), { target: { value: '50' } });
  fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
  await screen.findByText('绑定已变更或不属于该数据集');
  expect((screen.getByLabelText(/每页行数/) as HTMLInputElement).value).toBe('50');
  expect(screen.getByRole('button', { name: '保存分页登记' })).toBeTruthy();
});

it('removes an existing registration by switching back to preview mode', async () => {
  vi.mocked(saveBinding).mockResolvedValue({ id: 8 } as never);
  renderList([registered]);
  fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
  fireEvent.click(screen.getByRole('radio', { name: /单次响应预览/ }));
  await screen.findByText('保存后将移除已有分页登记，恢复为单次响应预览。');
  fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
  await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
  expect(vi.mocked(saveBinding).mock.calls[0][0].httpPagination).toBeNull();
});

it('keeps deleting bindings working', async () => {
  vi.mocked(deleteBinding).mockResolvedValue(undefined);
  window.confirm = vi.fn(() => true);
  renderList([mysql]);
  fireEvent.click(screen.getByRole('button', { name: '删除映射 MySQL / /players' }));
  await waitFor(() => expect(deleteBinding).toHaveBeenCalledWith(mysql));
});

describe('save lifecycle coordination (H03-UI-ASYNC-01)', () => {
  const previewNamed: Binding = { ...plain, name: 'Preview API / /players' };
  const renderTwoHttp = () => {
    const refresh = vi.fn();
    const view = render(
      <BindingList
        bindings={[registered, previewNamed]}
        routes={noRoutes}
        connectionTypes={{ 1: 'HTTP_JSON' }}
        refresh={refresh}
      />,
    );
    return { refresh, view };
  };

  it('gates every editor entry while a save is pending, so a late success cannot close another editor', async () => {
    let resolveSave!: (value: Binding) => void;
    vi.mocked(saveBinding).mockReturnValue(new Promise<Binding>((done) => (resolveSave = done)));
    const { refresh } = renderTwoHttp();
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.change(screen.getByLabelText(/每页行数/), { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    expect(saveBinding).toHaveBeenCalledTimes(1);
    // every toggle and delete entry is disabled while the save is in flight
    const toggles = screen.getAllByRole('button', { name: /分页登记/ });
    expect(toggles.every((button) => (button as HTMLButtonElement).disabled)).toBe(true);
    expect((screen.getByRole('button', { name: '删除映射 Page API / /players' }) as HTMLButtonElement).disabled).toBe(
      true,
    );
    // clicking the other binding's toggle is a no-op: the open editor is never replaced
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Preview API / /players' }));
    expect(
      (screen.getByRole('button', { name: '分页登记 Preview API / /players' }) as HTMLButtonElement).ariaExpanded,
    ).toBe('false');
    expect((screen.getByLabelText(/每页行数/) as HTMLInputElement).value).toBe('50');
    await act(async () => resolveSave({ ...registered, version: 4 }));
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1));
    expect(screen.queryByLabelText(/每页行数/)).toBeNull(); // the finished editor closed
  });

  it('re-enables the entries after the save finishes and opens the next editor cleanly', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...registered, version: 4 });
    const { refresh } = renderTwoHttp();
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1));
    const toggle = screen.getByRole('button', { name: '分页登记 Preview API / /players' }) as HTMLButtonElement;
    expect(toggle.disabled).toBe(false);
    fireEvent.click(toggle);
    // the unregistered binding starts in preview mode; switching shows the editable defaults
    fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
    expect((screen.getByLabelText(/每页行数/) as HTMLInputElement).value).toBe('100');
  });

  it('ignores a late success after the list was unmounted by a project or dataset switch', async () => {
    let resolveSave!: (value: Binding) => void;
    vi.mocked(saveBinding).mockReturnValue(new Promise<Binding>((done) => (resolveSave = done)));
    const { refresh, view } = renderTwoHttp();
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    view.unmount();
    await act(async () => resolveSave(registered));
    expect(refresh).not.toHaveBeenCalled(); // no refresh over the freshly mounted view
  });

  it('keeps the late failure inline while the editor stays open, without a global error', async () => {
    let rejectSave!: (reason: Error) => void;
    vi.mocked(saveBinding).mockReturnValue(new Promise<Binding>((_done, fail) => (rejectSave = fail)));
    const { refresh } = renderTwoHttp();
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.change(screen.getByLabelText(/每页行数/), { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await act(async () => rejectSave(new Error('绑定已变更或不属于该数据集')));
    await screen.findByText('绑定已变更或不属于该数据集');
    expect((screen.getByLabelText(/每页行数/) as HTMLInputElement).value).toBe('50'); // inputs kept
    expect(refresh).not.toHaveBeenCalled();
    expect(screen.getByRole<HTMLButtonElement>('button', { name: '保存分页登记' }).disabled).toBe(false); // retry possible
  });

  it('blocks duplicate submissions while a save request is in flight', async () => {
    let resolveSave!: (value: Binding) => void;
    vi.mocked(saveBinding).mockReturnValue(new Promise<Binding>((done) => (resolveSave = done)));
    renderTwoHttp();
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    const save = screen.getByRole('button', { name: '保存分页登记' });
    fireEvent.click(save);
    fireEvent.click(save); // disabled while busy: no second request
    expect(saveBinding).toHaveBeenCalledTimes(1);
    await act(async () => resolveSave(registered));
  });
});

describe('offset registration editing (H03-HTTP-OFFSET slice B)', () => {
  it('switches an offset binding to the cursor protocol with an exclusive payload (SWITCH-EVIDENCE-01)', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...cursorBinding, version: 4 } as never);
    renderList([offsetBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    // the offset registration is echoed first: active mode and offset fields
    expect((screen.getByRole('radio', { name: /登记 Offset 分页/ }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe('data.items');
    fireEvent.click(screen.getByRole('radio', { name: /登记游标分页/ }));
    // fill valid, distinguishable cursor fields (the cursor form starts from blank defaults)
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.cursor_items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.cursor_has_next' } });
    fireEvent.change(screen.getByLabelText(/下一页游标字段/), { target: { value: 'data.next_cursor' } });
    fireEvent.change(screen.getByLabelText(/游标参数名/), { target: { value: 'after' } });
    fireEvent.change(screen.getByLabelText(/每页行数/), { target: { value: '25' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(11); // the target binding
    expect(payload.version).toBe(3); // the loaded version travels with the payload
    expect(payload.httpCursorPagination).toMatchObject({
      itemsField: 'data.cursor_items',
      hasNextField: 'data.cursor_has_next',
      nextCursorField: 'data.next_cursor',
      cursorParam: 'after',
      pageSize: 25,
    });
    expect(payload.httpPagination).toBeNull(); // both other slots stay explicitly null
    expect(payload.httpOffsetPagination).toBeNull(); // the offset slot is cleared explicitly, never omitted
  });

  it('shows the accurate Offset read-mode summary instead of a preview badge', () => {
    renderList([offsetBinding]);
    expect(screen.getByText('Offset 分页 · 每窗 100 行')).toBeTruthy();
  });

  it('echoes the offset registration into the offset form, saves with mutually exclusive payload', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...offsetBinding, version: 4 } as never);
    renderList([offsetBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    // the offset radio is the active mode and the offset form echoes the stored fields
    expect((screen.getByRole('radio', { name: /登记 Offset 分页/ }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe('data.items');
    expect((screen.getByLabelText(/offset 回显字段/) as HTMLInputElement).value).toBe('data.offset');
    const limit = screen.getByLabelText(/每窗行数（必填）1–1000 行/) as HTMLInputElement;
    expect(limit.value).toBe('100');
    fireEvent.change(limit, { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(11);
    expect(payload.version).toBe(3); // the loaded version, conflicts surface verbatim
    expect(payload.httpOffsetPagination).toMatchObject({ limit: 50, offsetParam: 'offset' });
    expect(payload.httpPagination).toBeNull(); // the page slot stays explicitly empty
  });

  it('removes the offset registration by switching to preview: both slots null', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...offsetBinding, version: 4 } as never);
    renderList([offsetBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    fireEvent.click(screen.getByRole('radio', { name: /单次响应预览/ }));
    await screen.findByText('保存后将移除已有 Offset 分页登记，恢复为单次响应预览。');
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const payload = vi.mocked(saveBinding).mock.calls[0][0];
    expect(payload.httpOffsetPagination).toBeNull();
    expect(payload.httpPagination).toBeNull();
  });

  it('switches an offset binding to the page protocol with an exclusive payload', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...registered, version: 4 } as never);
    renderList([offsetBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const payload = vi.mocked(saveBinding).mock.calls[0][0];
    expect(payload.httpPagination).toBeTruthy();
    expect(payload.httpOffsetPagination).toBeNull();
  });

  it('blocks an invalid offset form with zero requests; a blank echo submits as null', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...offsetBinding, version: 4 } as never);
    renderList([offsetBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    const echo = screen.getByLabelText(/offset 回显字段/) as HTMLInputElement;
    fireEvent.change(echo, { target: { value: 'a'.repeat(64) + '.' + 'b'.repeat(64) } }); // 129 chars
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await screen.findByText(/offset 回显字段总长度不能超过 128 字符/);
    expect(saveBinding).not.toHaveBeenCalled();
    expect((screen.getByLabelText(/offset 回显字段/) as HTMLInputElement).value).toContain('bbbb');
    // a blank echo is legal: the same form now submits with offsetEchoField null
    fireEvent.change(echo, { target: { value: '   ' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    expect(vi.mocked(saveBinding).mock.calls[0][0].httpOffsetPagination?.offsetEchoField).toBeNull();
  });

  it('keeps the offset editor open with inputs and the server error when a save fails', async () => {
    vi.mocked(saveBinding).mockRejectedValue(new Error('绑定已变更或不属于该数据集'));
    renderList([offsetBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    fireEvent.change(screen.getByLabelText(/每窗行数（必填）1–1000 行/), { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await screen.findByText('绑定已变更或不属于该数据集');
    expect((screen.getByLabelText(/每窗行数（必填）1–1000 行/) as HTMLInputElement).value).toBe('50');
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe('data.items');
    expect((screen.getByRole('radio', { name: /登记 Offset 分页/ }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByRole('button', { name: '保存分页登记' }) as HTMLButtonElement).disabled).toBe(false);
  });

  it('locks mode switching and deletion while an offset save is in flight; a late result never touches another editor', async () => {
    let resolveSave!: (value: Binding) => void;
    vi.mocked(saveBinding).mockReturnValue(new Promise<Binding>((done) => (resolveSave = done)));
    const refresh = vi.fn();
    render(
      <BindingList
        bindings={[offsetBinding, { ...plain, id: 13, name: 'Preview API / /players' }]}
        routes={noRoutes}
        connectionTypes={{ 1: 'HTTP_JSON' }}
        refresh={refresh}
      />,
    );
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Offset API / /players' }));
    fireEvent.change(screen.getByLabelText(/每窗行数（必填）1–1000 行/), { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    expect(saveBinding).toHaveBeenCalledTimes(1);
    // every toggle and delete stays disabled while the save is in flight
    const toggles = screen.getAllByRole('button', { name: /分页登记/ });
    expect(toggles.every((button) => (button as HTMLButtonElement).disabled)).toBe(true);
    expect((screen.getByRole('button', { name: '删除映射 Offset API / /players' }) as HTMLButtonElement).disabled).toBe(
      true,
    );
    // switching modes mid-flight is blocked too: the busy state disables the mode radios
    // (jsdom still dispatches activation events on disabled controls, so the guard is
    // asserted through the disabled attribute — real browsers never activate them)
    await act(async () => {}); // flush the busy state
    expect((screen.getByRole('radio', { name: /单次响应预览/ }) as HTMLInputElement).disabled).toBe(true);
    expect((screen.getByRole('radio', { name: /登记 Offset 分页/ }) as HTMLInputElement).disabled).toBe(true);
    expect((screen.getByRole('radio', { name: /登记页码分页/ }) as HTMLInputElement).disabled).toBe(true);
    await act(async () => resolveSave({ ...offsetBinding, version: 4 }));
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1));
    expect(screen.queryByLabelText(/每窗行数（必填）/)).toBeNull(); // editor closed after success
  });

  it('switches a page binding to the offset protocol with an exclusive payload', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...offsetBinding, version: 4 } as never);
    renderList([registered]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    // the page registration echoes into the page form first…
    expect((screen.getByRole('radio', { name: /登记页码分页/ }) as HTMLInputElement).checked).toBe(true);
    fireEvent.click(screen.getByRole('radio', { name: /登记 Offset 分页/ }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(8);
    expect(payload.version).toBe(3);
    expect(payload.httpOffsetPagination).toBeTruthy();
    expect(payload.httpPagination).toBeNull(); // the page slot is cleared explicitly, never omitted
  });

  it('defensively shows both registrations as an anomaly instead of a preview badge', () => {
    renderList([{ ...offsetBinding, id: 12, httpPagination: registered.httpPagination }]);
    expect(screen.getByText('分页登记异常')).toBeTruthy();
  });

  it('keeps the page binding flows untouched: page save carries an explicit null offset', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...registered, version: 4 } as never);
    renderList([registered]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    expect(vi.mocked(saveBinding).mock.calls[0][0].httpOffsetPagination).toBeNull();
    expect(vi.mocked(saveBinding).mock.calls[0][0].httpPagination).toBeTruthy();
  });
});

describe('page echo total length contract (H03-UI-VALIDATION-02)', () => {
  const overLimit = 'a'.repeat(64) + '.' + 'b'.repeat(64); // 129 chars: every segment is valid

  it('blocks dataset creation and binding save when the echo exceeds 128 characters', async () => {
    renderCreate(httpSource);
    fillCreateForm();
    fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
    fireEvent.change(screen.getByLabelText(/页码回显字段/), { target: { value: overLimit } });
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await screen.findByText(/页码回显字段总长度不能超过 128 字符/);
    expect(createDataset).not.toHaveBeenCalled(); // no half-created dataset
    expect(saveBinding).not.toHaveBeenCalled(); // zero API requests
  });

  it('rejects an overlong echo on edit without any save request and keeps the input', async () => {
    renderList([registered]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.change(screen.getByLabelText(/页码回显字段/), { target: { value: overLimit } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await screen.findByText(/页码回显字段总长度不能超过 128 字符/);
    expect(saveBinding).not.toHaveBeenCalled(); // zero API requests
    expect((screen.getByLabelText(/页码回显字段/) as HTMLInputElement).value).toBe(overLimit);
  });
});

describe('required path total length contract (H03-UI-VALIDATION-01)', () => {
  const overLimit = 'a'.repeat(64) + '.' + 'b'.repeat(64); // 129 chars: every segment is valid

  it('blocks dataset creation and binding save when a required path exceeds 128 characters', async () => {
    renderCreate(httpSource);
    fillCreateForm();
    fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: overLimit } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await screen.findByText(/128 字符/);
    expect(createDataset).not.toHaveBeenCalled(); // no half-created dataset
    expect(saveBinding).not.toHaveBeenCalled();
  });

  it('rejects an overlong path on edit without any save request and keeps the input', async () => {
    renderList([registered]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: overLimit } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await screen.findByText(/128 字符/);
    expect(saveBinding).not.toHaveBeenCalled();
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe(overLimit);
  });
});

describe('cursor registration editing (H03-HTTP-CURSOR R2 structure regression)', () => {
  const fillCursorRequired = () => {
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
    fireEvent.change(screen.getByLabelText(/下一页游标字段/), { target: { value: 'data.next_cursor' } });
  };

  it('shows the accurate cursor read-mode summary instead of a preview badge', () => {
    renderList([cursorBinding]);
    expect(screen.getByText('游标分页 · 每页 100 行')).toBeTruthy();
  });

  it('echoes the cursor registration into the cursor form and saves with the version and exclusive slots', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...cursorBinding, version: 4 } as never);
    renderList([cursorBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Cursor API / /players' }));
    expect((screen.getByRole('radio', { name: /登记游标分页/ }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe('data.items');
    expect((screen.getByLabelText(/下一页游标字段/) as HTMLInputElement).value).toBe('data.next_cursor');
    const pageSize = screen.getByLabelText(/每页行数/) as HTMLInputElement;
    expect(pageSize.value).toBe('100');
    fireEvent.change(pageSize, { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(14);
    expect(payload.version).toBe(3); // the loaded version travels with the payload
    expect(payload.httpCursorPagination).toMatchObject({ pageSize: 50, nextCursorField: 'data.next_cursor' });
    expect(payload.httpPagination).toBeNull(); // both other slots stay explicitly null
    expect(payload.httpOffsetPagination).toBeNull();
  });

  it('removes the cursor registration by switching to preview: all three slots null', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...cursorBinding, version: 4 } as never);
    renderList([cursorBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Cursor API / /players' }));
    fireEvent.click(screen.getByRole('radio', { name: /单次响应预览/ }));
    await screen.findByText('保存后将移除已有游标分页登记，恢复为单次响应预览。');
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const payload = vi.mocked(saveBinding).mock.calls[0][0];
    expect(payload.httpCursorPagination).toBeNull();
    expect(payload.httpPagination).toBeNull();
    expect(payload.httpOffsetPagination).toBeNull();
  });

  it('switches a cursor binding to the page protocol with an exclusive payload', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...registered, version: 4 } as never);
    renderList([cursorBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Cursor API / /players' }));
    expect((screen.getByRole('radio', { name: /登记游标分页/ }) as HTMLInputElement).checked).toBe(true);
    fireEvent.click(screen.getByRole('radio', { name: /登记页码分页/ }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.has_next' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(14);
    expect(payload.httpPagination).toBeTruthy();
    expect(payload.httpCursorPagination).toBeNull(); // the cursor slot is cleared explicitly
    expect(payload.httpOffsetPagination).toBeNull();
  });

  it('switches a cursor binding to the offset protocol with an exclusive payload (SWITCH-EVIDENCE-01)', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...offsetBinding, version: 4 } as never);
    renderList([cursorBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Cursor API / /players' }));
    // the cursor registration is echoed first: active mode and cursor fields
    expect((screen.getByRole('radio', { name: /登记游标分页/ }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe('data.items');
    expect((screen.getByLabelText(/下一页游标字段/) as HTMLInputElement).value).toBe('data.next_cursor');
    fireEvent.click(screen.getByRole('radio', { name: /登记 Offset 分页/ }));
    // fill valid, distinguishable offset fields (the offset form starts from blank defaults)
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data.offset_items' } });
    fireEvent.change(screen.getByLabelText(/结束标记字段/), { target: { value: 'data.offset_has_next' } });
    fireEvent.change(screen.getByLabelText(/offset 回显字段/), { target: { value: 'data.offset' } });
    fireEvent.change(screen.getByLabelText(/offset 参数名/), { target: { value: 'start' } });
    fireEvent.change(screen.getByLabelText(/limit 参数名/), { target: { value: 'count' } });
    fireEvent.change(screen.getByLabelText(/每窗行数（必填）1–1000 行/), { target: { value: '25' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(14); // the target binding
    expect(payload.version).toBe(3); // the loaded version travels with the payload
    expect(payload.httpOffsetPagination).toMatchObject({
      itemsField: 'data.offset_items',
      hasNextField: 'data.offset_has_next',
      offsetEchoField: 'data.offset',
      offsetParam: 'start',
      limitParam: 'count',
      limit: 25,
    });
    expect(payload.httpPagination).toBeNull(); // both other slots stay explicitly null
    expect(payload.httpCursorPagination).toBeNull(); // the cursor slot is cleared explicitly, never omitted
  });

  it('switches a page binding to the cursor protocol with an exclusive payload', async () => {
    vi.mocked(saveBinding).mockResolvedValue({ ...cursorBinding, version: 4 } as never);
    renderList([registered]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Page API / /players' }));
    expect((screen.getByRole('radio', { name: /登记页码分页/ }) as HTMLInputElement).checked).toBe(true);
    fireEvent.click(screen.getByRole('radio', { name: /登记游标分页/ }));
    fillCursorRequired();
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const [payload, id] = vi.mocked(saveBinding).mock.calls[0];
    expect(id).toBe(8);
    expect(payload.httpCursorPagination).toBeTruthy();
    expect(payload.httpPagination).toBeNull(); // the page slot is cleared explicitly, never omitted
    expect(payload.httpOffsetPagination).toBeNull();
  });

  it('blocks an invalid cursor form on edit with zero requests and keeps the input', async () => {
    renderList([cursorBinding]);
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Cursor API / /players' }));
    fireEvent.change(screen.getByLabelText(/下一页游标字段/), { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    await screen.findByText(/下一页游标字段不能为空/);
    expect(saveBinding).not.toHaveBeenCalled(); // zero API requests
    expect((screen.getByLabelText(/数据数组字段/) as HTMLInputElement).value).toBe('data.items');
  });

  it('creates an HTTP binding with a cursor registration and explicit null page/offset slots', async () => {
    vi.mocked(createDataset).mockResolvedValue({ id: 7, gameId: 1, name: '玩家', key: 'players', fields, version: 0 });
    vi.mocked(saveBinding).mockResolvedValue({ id: 8 } as never);
    renderCreate(httpSource);
    fillCreateForm();
    fireEvent.click(screen.getByRole('radio', { name: /登记游标分页/ }));
    fillCursorRequired();
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(1));
    const payload = vi.mocked(saveBinding).mock.calls[0][0];
    expect(payload.httpCursorPagination).toMatchObject({
      itemsField: 'data.items',
      hasNextField: 'data.has_next',
      nextCursorField: 'data.next_cursor',
      cursorParam: 'cursor',
      pageSizeParam: null,
      pageSize: 100,
    });
    expect(payload.httpPagination).toBeNull();
    expect(payload.httpOffsetPagination).toBeNull();
  });

  it('blocks an invalid cursor registration at creation without any API call', async () => {
    renderCreate(httpSource);
    fillCreateForm();
    fireEvent.click(screen.getByRole('radio', { name: /登记游标分页/ }));
    fireEvent.change(screen.getByLabelText(/数据数组字段/), { target: { value: 'data items' } });
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await screen.findByText(/点路径/);
    expect(createDataset).not.toHaveBeenCalled(); // no half-created dataset
    expect(saveBinding).not.toHaveBeenCalled();
  });

  it('retries only the binding after a partial create, carrying the cursor slot on both attempts', async () => {
    vi.mocked(createDataset).mockResolvedValue({ id: 7, gameId: 1, name: '玩家', key: 'players', fields, version: 0 });
    vi.mocked(saveBinding)
      .mockRejectedValueOnce(new Error('映射校验失败'))
      .mockResolvedValueOnce({ id: 8 } as never);
    renderCreate(httpSource);
    fillCreateForm();
    fireEvent.click(screen.getByRole('radio', { name: /登记游标分页/ }));
    fillCursorRequired();
    fireEvent.click(screen.getByRole('button', { name: '保存数据映射' }));
    await screen.findByText('映射校验失败');
    fireEvent.click(screen.getByRole('button', { name: '继续保存绑定' }));
    await waitFor(() => expect(saveBinding).toHaveBeenCalledTimes(2));
    expect(createDataset).toHaveBeenCalledTimes(1); // the dataset is not re-created on retry
    expect(vi.mocked(saveBinding).mock.calls[1][0].datasetId).toBe(7);
    expect(vi.mocked(saveBinding).mock.calls[0][0].httpCursorPagination).toBeTruthy();
    expect(vi.mocked(saveBinding).mock.calls[1][0].httpCursorPagination).toBeTruthy();
  });

  it('locks mode switching and deletion while a cursor save is in flight', async () => {
    let resolveSave!: (value: Binding) => void;
    vi.mocked(saveBinding).mockReturnValue(new Promise<Binding>((done) => (resolveSave = done)));
    render(
      <BindingList
        bindings={[cursorBinding, { ...plain, id: 15, name: 'Preview API / /players' }]}
        routes={noRoutes}
        connectionTypes={{ 1: 'HTTP_JSON' }}
        refresh={() => {}}
      />,
    );
    fireEvent.click(screen.getByRole('button', { name: '分页登记 Cursor API / /players' }));
    fireEvent.click(screen.getByRole('button', { name: '保存分页登记' }));
    expect(saveBinding).toHaveBeenCalledTimes(1);
    await act(async () => {}); // flush the busy state
    const toggles = screen.getAllByRole('button', { name: /分页登记/ });
    expect(toggles.every((button) => (button as HTMLButtonElement).disabled)).toBe(true);
    expect((screen.getByRole('radio', { name: /单次响应预览/ }) as HTMLInputElement).disabled).toBe(true);
    expect((screen.getByRole('radio', { name: /登记游标分页/ }) as HTMLInputElement).disabled).toBe(true);
    await act(async () => resolveSave({ ...cursorBinding, version: 4 }));
    expect(
      (screen.getByRole('button', { name: '分页登记 Preview API / /players' }) as HTMLButtonElement).disabled,
    ).toBe(false); // entries re-enable once the save settles
  });
});
