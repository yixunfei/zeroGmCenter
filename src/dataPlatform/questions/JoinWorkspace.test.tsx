import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { questionCatalog } from './api';
import { JoinWorkspace } from './JoinWorkspace';
import { cancelJoin, runJoin, type JoinResult } from './joinApi';
import type { Question } from './types';

const scope = vi.hoisted(() => ({ gameId: 42, environmentId: null }));
vi.mock('../../scope', () => ({ useScope: () => scope }));
vi.mock('./api', () => ({ questionCatalog: vi.fn() }));
vi.mock('./joinApi', () => ({ runJoin: vi.fn(), cancelJoin: vi.fn() }));

function question(id: number, name: string, fields: string[], version: number): Question {
  return { id, name, owner: 'reader', version, definition: { fields } } as Question;
}

const rows: JoinResult = {
  joinId: 'mjoin-fixture',
  state: 'COMPLETED',
  joinType: 'LEFT',
  completeness: 'COMPLETE',
  exportable: false,
  columns: ['id', 'right.reward'],
  rows: [{ id: 10, 'right.reward': 'gold' }],
};

beforeEach(() => {
  scope.gameId = 42;
  vi.mocked(questionCatalog).mockResolvedValue({
    page: 0,
    hasMore: false,
    items: [question(1, '玩家', ['id', 'game_key'], 0), question(2, '奖励', ['player_id', 'game'], 4)],
  });
});

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

async function selectInputs() {
  const left = screen.getByRole('combobox', { name: '左侧查询' });
  const right = screen.getByRole('combobox', { name: '右侧查询' });
  await within(left).findByRole('option', { name: '玩家 · reader' });
  fireEvent.change(left, { target: { value: '1' } });
  fireEvent.change(right, { target: { value: '2' } });
  fireEvent.change(screen.getByRole('combobox', { name: '左侧关联键 1' }), { target: { value: 'id' } });
  fireEvent.change(screen.getByRole('combobox', { name: '右侧关联键 1' }), { target: { value: 'player_id' } });
}

describe('saved-query join', () => {
  it('submits the chosen versions and composite keys, and clears results after editing', async () => {
    vi.mocked(runJoin).mockResolvedValue(rows);
    render(<JoinWorkspace />);
    await selectInputs();
    fireEvent.click(screen.getByRole('button', { name: '增加关联键' }));
    fireEvent.change(screen.getByRole('combobox', { name: '左侧关联键 2' }), { target: { value: 'game_key' } });
    fireEvent.change(screen.getByRole('combobox', { name: '右侧关联键 2' }), { target: { value: 'game' } });
    fireEvent.change(screen.getByRole('combobox', { name: '关联方式' }), { target: { value: 'LEFT' } });
    fireEvent.click(screen.getByRole('button', { name: '执行关联' }));

    const table = await screen.findByRole('table');
    expect(within(table).getByRole('columnheader', { name: 'right.reward' })).toBeTruthy();
    expect(within(table).getByRole('cell', { name: 'gold' })).toBeTruthy();
    expect(runJoin).toHaveBeenCalledWith(
      expect.any(String),
      {
        joinType: 'LEFT',
        outputLimit: 200,
        left: { questionId: 1, questionVersion: 0, keyFields: ['id', 'game_key'] },
        right: { questionId: 2, questionVersion: 4, keyFields: ['player_id', 'game'] },
      },
      expect.any(AbortSignal),
    );
    fireEvent.click(screen.getByRole('button', { name: '移除关联键 2' }));
    expect(screen.queryByRole('table')).toBeNull();
  });

  it('cancels the running request and waits for the server terminal', async () => {
    let reject!: (failure: Error) => void;
    vi.mocked(runJoin).mockReturnValue(
      new Promise((_, fail) => {
        reject = fail;
      }),
    );
    vi.mocked(cancelJoin).mockResolvedValue(true);
    render(<JoinWorkspace />);
    await selectInputs();
    fireEvent.click(screen.getByRole('button', { name: '执行关联' }));
    fireEvent.click(screen.getByRole('button', { name: '取消关联' }));
    await screen.findByRole('button', { name: '正在取消…' });
    expect(cancelJoin).toHaveBeenCalledWith(vi.mocked(runJoin).mock.calls[0][0]);
    await act(() => reject(new Error('关联查询已取消')));
    expect((await screen.findByRole('alert')).textContent).toContain('关联查询已取消');
    expect(screen.queryByRole('table')).toBeNull();
  });

  it('cancels a running join when switching games and discards its response', async () => {
    let complete!: (result: JoinResult) => void;
    vi.mocked(runJoin).mockReturnValue(
      new Promise((resolve) => {
        complete = resolve;
      }),
    );
    vi.mocked(cancelJoin).mockResolvedValue(true);
    const view = render(<JoinWorkspace />);
    await selectInputs();
    fireEvent.click(screen.getByRole('button', { name: '执行关联' }));
    scope.gameId = 43;
    view.rerender(<JoinWorkspace />);
    const [id, , signal] = vi.mocked(runJoin).mock.calls[0];
    expect(signal.aborted).toBe(true);
    expect(cancelJoin).toHaveBeenCalledExactlyOnceWith(id);
    await act(() => complete(rows));
    expect(screen.queryByRole('table')).toBeNull();
  });
});
