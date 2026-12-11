import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ScheduleEditor } from './ScheduleEditor';
import { QuestionExecutionPanel } from './QuestionExecutionPanel';
import { questionFixture } from '../questions/questionFixtures';
import * as api from './api';
vi.mock('./api', () => ({ exportQuery: vi.fn(), executionLimits: vi.fn(), saveSchedule: vi.fn() }));
vi.mock('../../auth', () => ({ useAuth: () => ({ user: {} }), hasPermission: () => true }));
beforeEach(() => {
  vi.mocked(api.executionLimits).mockResolvedValue({
    rows: 100000,
    bytes: 50000000,
    dailyRows: 1000000,
    retentionSeconds: 86400,
  });
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});
it('pins query version and converts local schedule time to an instant', async () => {
  vi.mocked(api.saveSchedule).mockResolvedValue({} as api.Schedule);
  const saved = vi.fn();
  render(<ScheduleEditor question={questionFixture} onSaved={saved} onClose={vi.fn()} />);
  fireEvent.change(screen.getByLabelText('执行间隔'), { target: { value: '60' } });
  fireEvent.change(screen.getByLabelText(/首次运行时间/), { target: { value: '2026-10-01T09:30' } });
  fireEvent.click(screen.getByRole('button', { name: '校验并启用计划' }));
  await waitFor(() => expect(saved).toHaveBeenCalledOnce());
  expect(api.saveSchedule).toHaveBeenCalledWith(
    expect.objectContaining({
      questionId: 12,
      questionVersion: 3,
      intervalMinutes: 60,
      enabled: true,
      firstRunAt: new Date('2026-10-01T09:30').toISOString(),
    }),
    undefined,
  );
});
it('reuses an export submission key after an uncertain network response', async () => {
  vi.mocked(api.exportQuery)
    .mockRejectedValueOnce(new Error('连接中断'))
    .mockResolvedValueOnce({ id: 8 } as api.Job);
  render(<QuestionExecutionPanel question={questionFixture} />);
  fireEvent.click(screen.getByRole('button', { name: '导出完整结果' }));
  expect((await screen.findByRole('alert')).textContent).toContain('连接中断');
  fireEvent.click(screen.getByRole('button', { name: '导出完整结果' }));
  expect((await screen.findByRole('status')).textContent).toContain('任务 #8');
  expect(vi.mocked(api.exportQuery).mock.calls[0]).toEqual(vi.mocked(api.exportQuery).mock.calls[1]);
});

it('reports pending approval immediately after export submission', async () => {
  vi.mocked(api.exportQuery).mockResolvedValueOnce({ id: 9, status: 'QUEUED', approvalState: 'PENDING' } as api.Job);
  render(<QuestionExecutionPanel question={questionFixture} />);
  fireEvent.click(screen.getByRole('button', { name: '导出完整结果' }));
  expect((await screen.findByRole('status')).textContent).toContain('任务 #9 已提交，等待审批');
});

it('keeps the export draft and blocks falling back to saved values after a rejected parameterized run', async () => {
  vi.mocked(api.exportQuery).mockResolvedValueOnce({ id: 12 } as api.Job);
  const { rerender } = render(<QuestionExecutionPanel question={questionFixture} requiresRun />);
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: '导出完整结果' });
  expect(submit.disabled).toBe(true);
  fireEvent.change(screen.getByLabelText('导出行数上限'), { target: { value: '30' } });
  fireEvent.click(submit);
  expect(api.exportQuery).not.toHaveBeenCalled();

  const parameters = { level: '18' };
  rerender(<QuestionExecutionPanel question={questionFixture} parameters={parameters} />);
  fireEvent.click(submit);
  await screen.findByText(/任务 #12/);
  expect(api.exportQuery).toHaveBeenCalledExactlyOnceWith(12, 3, expect.any(String), 'CSV', {
    requestedMaxRows: 30,
    parameters,
  });
});

it('keeps separate retry keys for CSV and JSON', async () => {
  vi.mocked(api.exportQuery)
    .mockRejectedValueOnce(new Error('连接中断'))
    .mockResolvedValueOnce({ id: 10 } as api.Job)
    .mockResolvedValueOnce({ id: 11 } as api.Job);
  render(<QuestionExecutionPanel question={questionFixture} />);
  const submit = () => fireEvent.click(screen.getByRole('button', { name: '导出完整结果' }));
  submit();
  await screen.findByRole('alert');
  fireEvent.change(screen.getByLabelText('导出格式'), { target: { value: 'JSON' } });
  submit();
  await screen.findByText(/任务 #10/);
  fireEvent.change(screen.getByLabelText('导出格式'), { target: { value: 'CSV' } });
  submit();
  await screen.findByText(/任务 #11/);
  const [csv, json, retry] = vi.mocked(api.exportQuery).mock.calls;
  expect(csv[3]).toBe('CSV');
  expect(json[3]).toBe('JSON');
  expect(json[2]).not.toBe(csv[2]);
  expect(retry).toEqual(csv);
});
