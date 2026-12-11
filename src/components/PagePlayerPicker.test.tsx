import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import { readGameCharacter, type GameCharacter } from '../playerApi';
import { PagePlayerPicker } from './PagePlayerPicker';

vi.mock('../playerApi', () => ({ readGameCharacter: vi.fn() }));
vi.mock('../scope', () => ({ useScope: () => ({ gameId: 13, environmentId: 16 }) }));

afterEach(cleanup);

function Fixture() {
  const [value, setValue] = useState('');
  return (
    <PagePlayerPicker
      field={{ key: 'role', label: '目标角色', type: 'playerSelect' }}
      value={value}
      disabled={false}
      preview={false}
      onChange={setValue}
    />
  );
}

it('discards a cancelled lookup and clears the selected role when its input changes', async () => {
  let complete!: (result: GameCharacter) => void;
  const stale = new Promise<GameCharacter>((resolve) => {
    complete = resolve;
  });
  const read = vi.mocked(readGameCharacter);
  const current = '9007199254740997';
  read.mockReturnValueOnce(stale).mockResolvedValueOnce({ characterId: current, found: true, name: '目标' });
  render(<Fixture />);
  const input = screen.getByRole('searchbox', { name: '目标角色' });
  fireEvent.change(input, { target: { value: 'earlier' } });
  fireEvent.click(screen.getByRole('button', { name: '查询角色' }));
  fireEvent.change(input, { target: { value: current } });
  expect(read.mock.calls[0][1]?.aborted).toBe(true);
  fireEvent.keyDown(input, { key: 'Enter' });
  fireEvent.click(await screen.findByRole('button', { name: '选择 目标' }));
  expect(screen.getByRole('status').textContent).toBe('已选择 目标');
  await act(async () => complete({ characterId: 'earlier', found: true, name: '过时结果' }));
  expect(screen.queryByText('过时结果')).toBeNull();
  fireEvent.change(input, { target: { value: 'next' } });
  expect(screen.queryByRole('status')).toBeNull();
});
