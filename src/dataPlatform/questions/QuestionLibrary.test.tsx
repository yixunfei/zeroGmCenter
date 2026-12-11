import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useState } from 'react';
import { QuestionLibrary } from './QuestionLibrary';
import * as api from './api';
import { previewDataset, readableDatasets } from '../api';
import { questionFixture, datasetFixture, resultFixture } from './questionFixtures';
import type { ManagedQuestion, Question } from './types';

vi.mock('./api', () => ({
  questionDirectory: vi.fn(),
  getManagedQuestion: vi.fn(),
  copyQuestion: vi.fn(),
  changeQuestionSharing: vi.fn(),
  runQuestion: vi.fn(),
  questionPlan: vi.fn(),
  favoriteQuestion: vi.fn(),
  saveQuestion: vi.fn(),
  questionTeams: vi.fn(),
  deleteQuestion: vi.fn(),
}));
vi.mock('../api', () => ({
  previewDataset: vi.fn(),
  readableDatasets: vi.fn(),
  scopeOptions: () =>
    Promise.resolve({
      ENVIRONMENT: [
        { value: '4', label: '测试环境一' },
        { value: '5', label: '测试环境二' },
      ],
      REGION: [],
      CHANNEL: [],
      ZONE: [],
    }),
}));
vi.mock('../../scope', () => ({ useScope: () => ({ gameId: 1 }) }));
vi.mock('../../auth', () => ({ useAuth: () => ({ user: {} }), hasPermission: () => true }));
vi.mock('../../notifications', () => ({ useNotice: () => ({ success: vi.fn(), error: vi.fn() }) }));
const managed = (question: Question): ManagedQuestion => ({
  summary: { ...question, available: true, kind: 'DETAIL' },
  question,
  editable: question.editable,
  teamId: question.teamId,
  gameId: question.gameId,
});
beforeEach(() => {
  vi.mocked(api.questionDirectory).mockResolvedValue({
    items: [managed(questionFixture).summary],
    page: 0,
    hasMore: true,
  });
  vi.mocked(api.getManagedQuestion).mockResolvedValue(managed(questionFixture));
  vi.mocked(api.runQuestion).mockResolvedValue(resultFixture);
  vi.mocked(api.questionTeams).mockResolvedValue([]);
  vi.mocked(api.favoriteQuestion).mockResolvedValue();
  vi.mocked(readableDatasets).mockResolvedValue([datasetFixture]);
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

function Library() {
  const [selected, setSelected] = useState<number>();
  return <QuestionLibrary selected={selected} onSelect={setSelected} />;
}

it('searches the directory and runs the persisted definition version', async () => {
  render(<Library />);
  fireEvent.change(screen.getByRole('textbox', { name: '搜索保存的查询' }), { target: { value: '活跃' } });
  fireEvent.click(screen.getByRole('button', { name: '搜索' }));
  await waitFor(() => expect(api.questionDirectory).toHaveBeenLastCalledWith(1, '活跃', 0, false, '', undefined));
  fireEvent.click(screen.getByRole('button', { name: '下一页目录' }));
  await waitFor(() =>
    expect(api.questionDirectory).toHaveBeenLastCalledWith(1, '活跃', 1, false, '', {
      id: questionFixture.id,
      updatedAt: questionFixture.updatedAt,
    }),
  );
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
  fireEvent.click(await screen.findByRole('button', { name: '运行保存的查询' }));
  expect(await screen.findByText('Ada')).toBeTruthy();
  expect(api.runQuestion).toHaveBeenCalledWith(
    expect.objectContaining({ id: 12, version: 3 }),
    expect.any(AbortSignal),
  );
  fireEvent.click(screen.getByRole('button', { name: '收藏查询' }));
  await waitFor(() => expect(api.favoriteQuestion).toHaveBeenCalledWith(12, true));
});
it('copies into a private query and keeps editing distinct from copying', async () => {
  const copy = { ...questionFixture, id: 15, name: '我的副本', visibility: 'PRIVATE' as const };
  vi.mocked(api.copyQuestion).mockRejectedValueOnce(new Error('请求未返回')).mockResolvedValueOnce(copy);
  vi.mocked(api.getManagedQuestion).mockImplementation(async (id) => managed(id === copy.id ? copy : questionFixture));
  render(<Library />);
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
  fireEvent.click(await screen.findByRole('button', { name: '另存副本' }));
  const name = await screen.findByLabelText('查询名称');
  expect((name as HTMLInputElement).value).toBe('活跃玩家（副本）');
  fireEvent.change(name, { target: { value: '我的副本' } });
  fireEvent.click(screen.getByRole('button', { name: '创建私人副本' }));
  await screen.findByText('请求未返回');
  fireEvent.click(screen.getByRole('button', { name: '创建私人副本' }));
  await screen.findByRole('heading', { name: '我的副本' });
  expect(api.copyQuestion).toHaveBeenLastCalledWith(12, { name: '我的副本', version: 3 }, expect.any(String));
  expect(vi.mocked(api.copyQuestion).mock.calls[0]).toEqual(vi.mocked(api.copyQuestion).mock.calls[1]);
  fireEvent.click(screen.getByRole('button', { name: '编辑查询' }));
  expect(((await screen.findByLabelText('查询名称')) as HTMLInputElement).value).toBe('我的副本');
});

it('keeps a data-unavailable report in the visible catalogue and allows its owner to revoke sharing', async () => {
  const entry = managed(questionFixture);
  const unavailable = { ...entry, summary: { ...entry.summary, available: false, kind: null }, question: null };
  vi.mocked(api.questionDirectory).mockResolvedValue({ items: [unavailable.summary], page: 0, hasMore: false });
  vi.mocked(api.getManagedQuestion).mockResolvedValue(unavailable);
  vi.mocked(api.changeQuestionSharing).mockResolvedValue(unavailable);
  render(<Library />);
  fireEvent.change(screen.getByLabelText('可见性'), { target: { value: 'PROJECT' } });
  await waitFor(() => expect(api.questionDirectory).toHaveBeenLastCalledWith(1, '', 0, false, 'PROJECT', undefined));
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家.*数据不可用/ }));
  await screen.findByText(/当前数据集、范围或字段不可用/);
  expect(screen.queryByRole('button', { name: '运行保存的查询' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '管理共享' }));
  fireEvent.click(screen.getByRole('button', { name: '撤销共享' }));
  await waitFor(() =>
    expect(api.changeQuestionSharing).toHaveBeenCalledWith(12, { version: 3, visibility: 'PRIVATE', teamId: null }),
  );
});

it('previews the edited projection without saving and removes the result on a further edit', async () => {
  vi.mocked(previewDataset).mockResolvedValue(resultFixture);
  render(<Library />);
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
  fireEvent.click(await screen.findByRole('button', { name: '编辑查询' }));
  fireEvent.click(await screen.findByRole('button', { name: '前移字段 level' }));
  fireEvent.click(screen.getByRole('button', { name: '预览当前草稿' }));
  expect(await screen.findByText('Ada')).toBeTruthy();
  expect(previewDataset).toHaveBeenCalledWith(
    datasetFixture.id,
    {
      ...questionFixture.definition,
      fields: ['level', 'name'],
    },
    false,
    expect.any(AbortSignal),
  );
  fireEvent.click(screen.getByRole('button', { name: '前移字段 name' }));
  expect(screen.queryByText('Ada')).toBeNull();
  expect(api.saveQuestion).not.toHaveBeenCalled();
});

it('keeps the complete edit draft while scopes are checked and only saves against the current readable scope', async () => {
  let finishFirstScope!: (datasets: (typeof datasetFixture)[]) => void;
  let finishSecondScope!: (datasets: (typeof datasetFixture)[]) => void;
  vi.mocked(readableDatasets)
    .mockResolvedValueOnce([datasetFixture])
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishFirstScope = resolve;
        }),
    )
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishSecondScope = resolve;
        }),
    );
  vi.mocked(api.saveQuestion).mockResolvedValue(questionFixture);
  render(<Library />);
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
  fireEvent.click(await screen.findByRole('button', { name: '编辑查询' }));
  const name = await screen.findByLabelText('查询名称');
  const description = screen.getByLabelText('查询说明');
  const title = screen.getByLabelText('结果标题');
  fireEvent.change(name, { target: { value: '保留的查询草稿' } });
  fireEvent.change(description, { target: { value: '保留的草稿说明' } });
  fireEvent.change(title, { target: { value: '保留的结果标题' } });
  fireEvent.click(await screen.findByRole('button', { name: '前移字段 level' }));
  const environment = await screen.findByLabelText('环境选择');
  fireEvent.change(environment, { target: { value: '4' } });
  await waitFor(() =>
    expect(readableDatasets).toHaveBeenLastCalledWith(1, expect.objectContaining({ environmentId: 4 })),
  );
  fireEvent.change(environment, { target: { value: '5' } });
  await waitFor(() =>
    expect(readableDatasets).toHaveBeenLastCalledWith(1, expect.objectContaining({ environmentId: 5 })),
  );
  await act(async () => finishFirstScope([datasetFixture]));

  const saveButton = () => screen.queryByRole<HTMLButtonElement>('button', { name: '校验并保存查询' });
  expect(saveButton()?.disabled ?? true).toBe(true);
  expect(screen.queryByRole('button', { name: '预览当前草稿' })).toBeNull();
  const blockedForm = saveButton()?.form;
  if (blockedForm) fireEvent.submit(blockedForm);
  expect(api.saveQuestion).not.toHaveBeenCalled();

  await act(async () => finishSecondScope([]));
  await screen.findByRole('heading', { name: '此范围内无法读取原数据集' });
  expect(saveButton()?.disabled ?? true).toBe(true);
  fireEvent.change(environment, { target: { value: '4' } });
  await waitFor(() => expect(saveButton()?.disabled).toBe(false));
  expect(screen.getByLabelText<HTMLInputElement>('查询名称').value).toBe('保留的查询草稿');
  expect(screen.getByLabelText<HTMLInputElement>('查询说明').value).toBe('保留的草稿说明');
  expect(screen.getByLabelText<HTMLInputElement>('结果标题').value).toBe('保留的结果标题');
  fireEvent.click(saveButton()!);
  await waitFor(() =>
    expect(api.saveQuestion).toHaveBeenCalledWith(
      expect.objectContaining({
        version: questionFixture.version,
        name: '保留的查询草稿',
        description: '保留的草稿说明',
        presentation: expect.objectContaining({ title: '保留的结果标题' }),
        definition: expect.objectContaining({
          context: expect.objectContaining({ environmentId: 4 }),
          fields: ['level', 'name'],
        }),
      }),
      questionFixture.id,
      expect.any(String),
    ),
  );
});

it('focuses the safe delete action, restores the trigger on cancel, and deletes the confirmed version', async () => {
  vi.mocked(api.deleteQuestion).mockResolvedValue();
  render(<Library />);
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
  fireEvent.click(await screen.findByRole('button', { name: '删除查询' }));
  const keep = screen.getByRole('button', { name: '保留查询' });
  expect(document.activeElement).toBe(keep);
  fireEvent.keyDown(keep, { key: 'Escape' });
  expect(document.activeElement).toBe(screen.getByRole('button', { name: '删除查询' }));
  expect(api.deleteQuestion).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '删除查询' }));
  fireEvent.click(screen.getByRole('button', { name: '保留查询' }));
  expect(document.activeElement).toBe(screen.getByRole('button', { name: '删除查询' }));
  expect(screen.queryByRole('button', { name: '确认删除查询' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '删除查询' }));
  const confirm = screen.getByRole('button', { name: '确认删除查询' });
  confirm.focus();
  fireEvent.click(confirm);
  await waitFor(() => expect(api.deleteQuestion).toHaveBeenCalledWith(expect.objectContaining({ id: 12, version: 3 })));
  expect(await screen.findByRole('heading', { name: '选择一个保存的查询' })).toBeTruthy();
  expect(document.activeElement).toBe(screen.getByRole('textbox', { name: '搜索保存的查询' }));
});

it('refreshes the directory without clearing a newer selection when an earlier delete finishes', async () => {
  const another = { ...questionFixture, id: 13, name: '另一个查询' };
  let complete: () => void = () => {};
  let removed = false;
  vi.mocked(api.deleteQuestion).mockImplementation(
    () =>
      new Promise<void>((resolve) => {
        complete = () => {
          removed = true;
          resolve();
        };
      }),
  );
  vi.mocked(api.questionDirectory).mockImplementation(async () => ({
    items: (removed ? [another] : [questionFixture, another]).map((entry) => managed(entry).summary),
    page: 0,
    hasMore: false,
  }));
  vi.mocked(api.getManagedQuestion).mockImplementation(async (id) =>
    managed(id === another.id ? another : questionFixture),
  );
  render(<Library />);
  fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
  fireEvent.click(await screen.findByRole('button', { name: '删除查询' }));
  fireEvent.click(screen.getByRole('button', { name: '确认删除查询' }));
  expect(api.deleteQuestion).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', { name: /另一个查询/ }));
  await screen.findByRole('heading', { name: '另一个查询' });
  const search = screen.getByRole('textbox', { name: '搜索保存的查询' });
  search.focus();
  await act(async () => complete());
  expect(screen.queryByRole('button', { name: /活跃玩家/ })).toBeNull();
  expect(screen.getByRole('heading', { name: '另一个查询' })).toBeTruthy();
  expect(document.activeElement).toBe(search);
});

it.each(['copy', 'conflict draft'] as const)(
  'keeps the newer report selected when a %s is saved after navigation',
  async (path) => {
    const another = { ...questionFixture, id: 13, name: '另一个查询' };
    const copy = { ...questionFixture, id: 15, name: '刚保存的副本', visibility: 'PRIVATE' as const };
    let complete: () => void = () => {};
    let created = false;
    const delayedCopy = () =>
      new Promise<Question>((resolve) => {
        complete = () => {
          created = true;
          resolve(copy);
        };
      });
    vi.mocked(api.questionDirectory).mockImplementation(async () => ({
      items: (created ? [questionFixture, another, copy] : [questionFixture, another]).map(
        (entry) => managed(entry).summary,
      ),
      page: 0,
      hasMore: false,
    }));
    vi.mocked(api.getManagedQuestion).mockImplementation(async (id) =>
      managed(id === copy.id ? copy : id === another.id ? another : questionFixture),
    );
    render(<Library />);
    fireEvent.click(await screen.findByRole('button', { name: /活跃玩家/ }));
    if (path === 'copy') {
      vi.mocked(api.copyQuestion).mockReset().mockImplementation(delayedCopy);
      fireEvent.click(await screen.findByRole('button', { name: '另存副本' }));
      fireEvent.click(screen.getByRole('button', { name: '创建私人副本' }));
      expect(api.copyQuestion).toHaveBeenCalledTimes(1);
    } else {
      vi.mocked(api.saveQuestion)
        .mockReset()
        .mockRejectedValueOnce(Object.assign(new Error('保存版本已变更'), { code: 'QUESTION_VERSION_CONFLICT' }))
        .mockImplementation(delayedCopy);
      fireEvent.click(await screen.findByRole('button', { name: '编辑查询' }));
      const save = () => screen.getByRole('button', { name: '校验并保存查询' }) as HTMLButtonElement;
      await waitFor(() => expect(save().disabled).toBe(false));
      fireEvent.click(save());
      fireEvent.click(await screen.findByRole('button', { name: '改为另存草稿' }));
      fireEvent.click(save());
      expect(api.saveQuestion).toHaveBeenCalledTimes(2);
    }
    fireEvent.click(screen.getByRole('button', { name: /另一个查询/ }));
    await screen.findByRole('heading', { name: '另一个查询' });
    await act(async () => complete());
    await screen.findByRole('button', { name: /刚保存的副本/ });
    expect(screen.getByRole('heading', { name: '另一个查询' })).toBeTruthy();
    expect(api.getManagedQuestion).not.toHaveBeenCalledWith(copy.id);
  },
);
