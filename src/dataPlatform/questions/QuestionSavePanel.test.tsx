import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { QuestionSavePanel } from './QuestionSavePanel';
import { AdHocQueryEditor } from './AdHocQueryEditor';
import * as api from './api';
import { datasetFixture, questionFixture } from './questionFixtures';

vi.mock('./api', () => ({ questionTeams: vi.fn(), saveQuestion: vi.fn() }));
vi.mock('../../auth', () => ({ useAuth: () => ({ user: {} }), hasPermission: () => true }));
beforeEach(() => {
  vi.mocked(api.questionTeams).mockResolvedValue([{ id: 8, name: '运营团队' }]);
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

it('submits typed team sharing and pins the edited version', async () => {
  vi.mocked(api.saveQuestion).mockResolvedValue({ ...questionFixture, version: 4 });
  const onSaved = vi.fn();
  render(
    <QuestionSavePanel
      gameId={1}
      datasetId={2}
      definition={questionFixture.definition}
      editing={questionFixture}
      onSaved={onSaved}
      onClose={() => {}}
    />,
  );
  fireEvent.change(screen.getByLabelText('共享范围'), { target: { value: 'TEAM' } });
  await screen.findByRole('option', { name: '运营团队' });
  fireEvent.change(screen.getByLabelText('共享团队'), { target: { value: '8' } });
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  await waitFor(() => expect(onSaved).toHaveBeenCalled());
  expect(api.saveQuestion).toHaveBeenCalledWith(
    expect.objectContaining({ visibility: 'TEAM', teamId: 8, version: 3 }),
    12,
    expect.any(String),
  );
});
it('retains the form after a failed save and retries with private defaults', async () => {
  vi.mocked(api.saveQuestion).mockRejectedValueOnce(new Error('配置已改变')).mockResolvedValueOnce(questionFixture);
  render(
    <QuestionSavePanel
      gameId={1}
      datasetId={2}
      definition={questionFixture.definition}
      onSaved={() => {}}
      onClose={() => {}}
    />,
  );
  fireEvent.change(screen.getByLabelText('查询名称'), { target: { value: '新查询' } });
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  await screen.findByText('配置已改变');
  expect((screen.getByLabelText('查询名称') as HTMLInputElement).value).toBe('新查询');
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  await waitFor(() => expect(api.saveQuestion).toHaveBeenCalledTimes(2));
  expect(api.saveQuestion).toHaveBeenLastCalledWith(
    expect.objectContaining({ visibility: 'PRIVATE', teamId: null, name: '新查询' }),
    undefined,
    expect.any(String),
  );
  expect(vi.mocked(api.saveQuestion).mock.calls[0]).toEqual(vi.mocked(api.saveQuestion).mock.calls[1]);
});
it('locks the full query editor during save and preserves metadata while changing fields before saving', async () => {
  let finish!: (value: typeof questionFixture) => void;
  vi.mocked(api.saveQuestion).mockReturnValue(
    new Promise((resolve) => {
      finish = resolve;
    }),
  );
  render(
    <MemoryRouter>
      <AdHocQueryEditor dataset={datasetFixture} context={questionFixture.definition.context} />
    </MemoryRouter>,
  );
  fireEvent.click(screen.getByRole('button', { name: '保存查询' }));
  fireEvent.change(screen.getByLabelText('查询名称'), { target: { value: '新查询' } });
  fireEvent.click(screen.getByRole('button', { name: '前移字段 level' }));
  expect((screen.getByLabelText('查询名称') as HTMLInputElement).value).toBe('新查询');
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  expect(screen.getByRole('button', { name: '前移字段 name' }).closest('fieldset[disabled]')).not.toBeNull();
  expect(screen.getByLabelText('查询名称').closest('fieldset[disabled]')).not.toBeNull();
  await act(async () => finish(questionFixture));
  expect(await screen.findByText(/已保存「活跃玩家」/)).toBeTruthy();
  expect(screen.getByRole('link', { name: '打开已保存查询' }).getAttribute('href')).toBe('/queries?question=12');
  expect(api.saveQuestion).toHaveBeenCalledWith(
    expect.objectContaining({ definition: expect.objectContaining({ fields: ['level', 'name'] }) }),
    undefined,
    expect.any(String),
  );
});

it('preserves the stale draft and creates a private copy only after explicit submission', async () => {
  const conflict = Object.assign(new Error('保存版本已变更'), { status: 409, code: 'QUESTION_VERSION_CONFLICT' });
  vi.mocked(api.saveQuestion)
    .mockRejectedValueOnce(conflict)
    .mockResolvedValueOnce({ ...questionFixture, id: 17 });
  const onSaved = vi.fn();
  const onReload = vi.fn();
  render(
    <QuestionSavePanel
      gameId={1}
      datasetId={2}
      definition={questionFixture.definition}
      editing={questionFixture}
      onSaved={onSaved}
      onClose={() => {}}
      onReload={onReload}
    />,
  );
  fireEvent.change(screen.getByLabelText('查询名称'), { target: { value: '本地草稿' } });
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: '校验并保存查询' });
  fireEvent.click(submit);
  await screen.findByText('保存版本已变更');
  expect(submit.disabled).toBe(true);
  expect(screen.getByLabelText<HTMLInputElement>('查询名称').value).toBe('本地草稿');
  fireEvent.click(screen.getByRole('button', { name: '改为另存草稿' }));
  expect(api.saveQuestion).toHaveBeenCalledTimes(1);
  expect(onReload).not.toHaveBeenCalled();
  fireEvent.click(submit);
  await waitFor(() => expect(onSaved).toHaveBeenCalled());
  expect(api.saveQuestion).toHaveBeenLastCalledWith(
    expect.objectContaining({ name: '本地草稿', visibility: 'PRIVATE', teamId: null, version: 0 }),
    undefined,
    expect.any(String),
  );
});

it('inherits the visible chart for a copy while a metadata update leaves the personal preference alone', async () => {
  const view = { view: 'line' as const, group: 'name', metric: '__gm_metric_0' };
  const source = {
    ...questionFixture,
    definition: {
      ...questionFixture.definition,
      aggregation: { groups: ['name'], metrics: [{ operation: 'COUNT_ROWS' as const, field: null }] },
    },
    sharedVisualization: { config: view, contributor: 'operator', updatedAt: questionFixture.updatedAt },
  };
  const props = { gameId: 1, datasetId: 2, definition: source.definition, source, onSaved: vi.fn(), onClose: vi.fn() };
  vi.mocked(api.saveQuestion).mockResolvedValue(source);
  const first = render(<QuestionSavePanel {...props} editing={source} />);
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  await waitFor(() => expect(props.onSaved).toHaveBeenCalledTimes(1));
  expect(api.saveQuestion).toHaveBeenLastCalledWith(
    expect.objectContaining({ defaultView: undefined }),
    source.id,
    expect.any(String),
  );
  first.unmount();
  render(<QuestionSavePanel {...props} />);
  fireEvent.change(screen.getByLabelText('查询名称'), { target: { value: '趋势副本' } });
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  await waitFor(() => expect(props.onSaved).toHaveBeenCalledTimes(2));
  expect(api.saveQuestion).toHaveBeenLastCalledWith(
    expect.objectContaining({ defaultView: view }),
    undefined,
    expect.any(String),
  );
});

it('saves the released scalar filter, custom metric name and a default chart together', async () => {
  vi.mocked(api.saveQuestion).mockResolvedValue(questionFixture);
  const definition = {
    ...questionFixture.definition,
    filters: [{ field: 'level', operator: 'GTE' as const, value: '10' }],
    aggregation: { groups: ['name'], metrics: [{ operation: 'COUNT_ROWS' as const, field: null }] },
  };
  render(<QuestionSavePanel gameId={1} datasetId={2} definition={definition} onSaved={() => {}} onClose={() => {}} />);
  fireEvent.change(screen.getByLabelText('查询名称'), { target: { value: '运营统计' } });
  fireEvent.click(screen.getByRole('checkbox', { name: 'level' }));
  fireEvent.change(screen.getByLabelText(/指标显示名 1/), { target: { value: 'Active players' } });
  fireEvent.change(screen.getByLabelText('默认展示'), { target: { value: 'bar' } });
  fireEvent.click(screen.getByRole('button', { name: '校验并保存查询' }));
  await waitFor(() =>
    expect(api.saveQuestion).toHaveBeenCalledWith(
      expect.objectContaining({
        presentation: { runParameters: ['level'], metricLabels: { __gm_metric_0: 'Active players' } },
        defaultView: { view: 'bar', group: 'name', metric: '__gm_metric_0' },
      }),
      undefined,
      expect.any(String),
    ),
  );
});
