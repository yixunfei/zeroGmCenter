import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { WorkflowDefinitionEditor } from './WorkflowDefinitionEditor';
import { WorkflowTasksPanel } from './WorkflowTasksPanel';
import { approvalSettings, EMPTY_APPROVAL } from './workflowApproval';
import { resourceRequest, useResourceList } from './useResourceList';

const notice = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }));
vi.mock('../../notifications', () => ({ useNotice: () => notice }));
vi.mock('./useResourceList', () => ({ resourceRequest: vi.fn(), useResourceList: vi.fn() }));
const send = vi.mocked(resourceRequest),
  list = vi.mocked(useResourceList);
const reload = vi.fn(async () => {});
afterEach(cleanup);
beforeEach(() => {
  vi.clearAllMocks();
  send.mockResolvedValue({});
});

function editor() {
  render(<WorkflowDefinitionEditor commandRead={false} reload={reload} />);
  fireEvent.click(screen.getByRole('button', { name: '发布流程版本' }));
  fireEvent.change(screen.getByLabelText('流程标识'), { target: { value: 'support-review' } });
  return screen.getByRole('button', { name: '发布版本' }).closest('form')!;
}

describe('workflow approval configuration and state', () => {
  it('publishes human inputs as named approval and paired escalation fields', async () => {
    const form = editor();
    fireEvent.change(screen.getByLabelText('初始审批人'), { target: { value: 'first，second' } });
    fireEvent.change(screen.getByLabelText('所需批准人数'), { target: { value: '2' } });
    fireEvent.change(screen.getByLabelText('升级等待（秒）'), { target: { value: '60' } });
    fireEvent.change(screen.getByLabelText('升级角色标识'), { target: { value: 'SUPPORT_LEAD' } });
    fireEvent.submit(form);
    await waitFor(() => expect(reload).toHaveBeenCalledOnce());
    expect(send).toHaveBeenCalledWith('/api/workflows/definitions?key=support-review&version=1', 'POST', {
      runtime: 'GRAPH',
      nodes: [
        { key: 'start', type: 'START', next: 'review' },
        {
          key: 'review',
          type: 'APPROVAL',
          next: 'end',
          approvalsRequired: 2,
          approvers: ['first', 'second'],
          escalateAfterSeconds: 60,
          escalateToRole: 'SUPPORT_LEAD',
        },
        { key: 'end', type: 'END' },
      ],
    });
  });

  it('leaves an unconfigured approval eligible under the existing permission rules', async () => {
    fireEvent.submit(editor());
    await waitFor(() => expect(send).toHaveBeenCalledOnce());
    const request = send.mock.calls[0][2] as { nodes: Record<string, unknown>[] };
    expect(request.nodes[1]).toEqual({ key: 'review', type: 'APPROVAL', next: 'end', approvalsRequired: 1 });
  });

  it('preserves the draft and blocks an incomplete policy before the request', () => {
    const form = editor();
    fireEvent.change(screen.getByLabelText('初始审批人'), { target: { value: 'first' } });
    fireEvent.change(screen.getByLabelText('升级角色标识'), { target: { value: 'SUPPORT_LEAD' } });
    fireEvent.submit(form);
    expect(send).not.toHaveBeenCalled();
    expect(notice.error).toHaveBeenCalledOnce();
    expect(screen.getByLabelText('初始审批人')).toHaveValue('first');
    expect(screen.getByLabelText('升级角色标识')).toHaveValue('SUPPORT_LEAD');
  });

  it('sends one publication while its response is pending', async () => {
    let finish!: (value: unknown) => void;
    send.mockImplementation(
      () =>
        new Promise((resolve) => {
          finish = resolve;
        }),
    );
    const form = editor();
    fireEvent.submit(form);
    fireEvent.submit(form);
    expect(send).toHaveBeenCalledOnce();
    expect(screen.getByLabelText('初始审批人')).toBeDisabled();
    finish({});
    await waitFor(() => expect(screen.getByLabelText('初始审批人')).toBeEnabled());
  });

  it('displays persisted assignments, votes and actual escalation and can refresh', () => {
    list.mockReturnValue({
      items: [
        {
          id: 1,
          nodeKey: 'review',
          nodeType: 'APPROVAL',
          status: 'ESCALATED',
          approvalsRequired: 2,
          approvalsReceived: 1,
          approversJson: '["first","second"]',
          escalateAfterSeconds: 60,
          escalateToRole: 'SUPPORT_LEAD',
          escalatedAt: '2026-11-27T00:00:00Z',
        },
      ],
      busy: false,
      reload,
      act: vi.fn(),
    });
    render(
      <MemoryRouter>
        <WorkflowTasksPanel id={7} graph close={() => {}} />
      </MemoryRouter>,
    );
    expect(screen.getByText(/review · ESCALATED · 1\/2/)).toBeInTheDocument();
    expect(screen.getByText(/初始审批人：first、second/)).toBeInTheDocument();
    expect(screen.getByText(/升级策略：激活后 60 秒 → 角色 SUPPORT_LEAD · 已升级/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '刷新任务' }));
    expect(reload).toHaveBeenCalledOnce();
  });

  it('does not advertise activation of old legacy escalation fields', () => {
    list.mockReturnValue({
      items: [
        {
          id: 1,
          nodeKey: 'review',
          nodeType: 'APPROVAL',
          status: 'PENDING',
          approvalsRequired: 1,
          approvalsReceived: 0,
          approversJson: 'invalid',
          escalateAfterSeconds: 60,
          escalateToRole: 'ADMIN',
        },
      ],
      busy: false,
      reload,
      act: vi.fn(),
    });
    render(
      <MemoryRouter>
        <WorkflowTasksPanel id={7} graph={false} close={() => {}} />
      </MemoryRouter>,
    );
    expect(screen.getByText(/历史审批方式处理，升级策略未启用/)).toBeInTheDocument();
    expect(screen.getByText(/审批人配置当前不可显示/)).toBeInTheDocument();
    expect(screen.queryByText(/升级策略：激活后/)).not.toBeInTheDocument();
  });

  it('rejects duplicates, impossible countersigns, unassigned escalation and noninteger delays', () => {
    expect(() => approvalSettings({ ...EMPTY_APPROVAL, approversText: 'first,first' })).toThrow('不能重复');
    expect(() => approvalSettings({ ...EMPTY_APPROVAL, approversText: 'first', approvals: 2 })).toThrow('所需人数');
    expect(() => approvalSettings({ ...EMPTY_APPROVAL, escalationSeconds: '60', escalationRole: 'ADMIN' })).toThrow(
      '初始审批人',
    );
    for (const seconds of ['0', '-1', '1.5', '1e2', '2592001'])
      expect(() =>
        approvalSettings({
          ...EMPTY_APPROVAL,
          approversText: 'first',
          escalationSeconds: seconds,
          escalationRole: 'ADMIN',
        }),
      ).toThrow('升级等待秒数');
  });
});
