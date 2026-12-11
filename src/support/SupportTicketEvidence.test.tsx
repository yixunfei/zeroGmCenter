import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { SupportTicketEvidence } from './SupportTicketEvidence';
import { downloadEvidence, readEvidence, uploadEvidence, type EvidenceListing } from './supportEvidenceApi';
import { downloadFile } from '../download';
import type { TicketSummary } from './supportApi';

let writable = true;
vi.mock('../auth', () => ({ useAuth: () => ({ user: { username: 'operator' } }), hasPermission: () => writable }));
vi.mock('../download', () => ({ downloadFile: vi.fn() }));
vi.mock('./supportEvidenceApi', async (original) => ({
  ...(await original<typeof import('./supportEvidenceApi')>()),
  readEvidence: vi.fn(),
  uploadEvidence: vi.fn(),
  downloadEvidence: vi.fn(),
}));
const id = '9007199254740993';
const ticket: TicketSummary = {
  id,
  title: '原件核对',
  status: 'OPEN',
  version: '0',
  createdBy: 'owner',
  createdAt: '',
  updatedAt: '',
};
const original = new File(['原始材料'], '原件.bin', { type: 'application/octet-stream' });
const saved = {
  id: '9007199254740995',
  filename: '原件.bin',
  bytes: original.size,
  sha256: 'a'.repeat(64),
  caption: '原始材料说明',
  uploadedBy: 'owner',
  createdAt: '2026-11-27T00:00:00Z',
};
const listing: EvidenceListing = {
  items: [],
  nextAfter: null,
  limits: { maxFileBytes: 64, maxFilesPerTicket: 2, maxTicketBytes: 96, maxTenantBytes: 128 },
};
beforeEach(() => {
  writable = true;
  vi.resetAllMocks();
  vi.mocked(readEvidence).mockResolvedValue(listing);
  vi.mocked(uploadEvidence).mockResolvedValue({ ticket: { ...ticket, version: '1' }, evidence: saved });
});
afterEach(cleanup);

// fireEvent supplies a wrapper FileList, not a native picker selection; Chrome verifies native form submission.
function submitUpload() {
  const form = screen.getByLabelText('证据文件').closest('form');
  if (!form) throw new Error('Missing evidence upload form');
  fireEvent.submit(form);
}

async function choose(file = original) {
  await waitFor(() => expect(screen.getByLabelText('证据文件')).toBeEnabled());
  fireEvent.change(screen.getByLabelText('证据文件'), { target: { files: [file] } });
  fireEvent.change(screen.getByLabelText('证据说明'), { target: { value: '原始材料说明' } });
}

it('retains the original file and request key for unknown-result replay and blocks double upload', async () => {
  let reject!: (error: Error) => void;
  vi.mocked(uploadEvidence)
    .mockReturnValueOnce(
      new Promise((_resolve, fail) => {
        reject = fail;
      }),
    )
    .mockResolvedValueOnce({ ticket: { ...ticket, version: '1' }, evidence: saved });
  render(<SupportTicketEvidence id={id} ticket={ticket} refresh={vi.fn()} />);
  await choose();
  submitUpload();
  expect(screen.getByRole('button', { name: '正在上传…' })).toBeDisabled();
  submitUpload();
  expect(uploadEvidence).toHaveBeenCalledTimes(1);
  reject(new Error('响应不明'));
  await screen.findByText('响应不明');
  expect((screen.getByLabelText('证据文件') as HTMLInputElement).files?.[0]).toBe(original);
  vi.mocked(readEvidence).mockResolvedValue({ ...listing, limits: { ...listing.limits, maxFileBytes: 1 } });
  fireEvent.click(screen.getByRole('button', { name: '刷新证据' }));
  await screen.findByText(/单文件上限 1 字节/);
  submitUpload();
  await waitFor(() => expect(uploadEvidence).toHaveBeenCalledTimes(2));
  const [first, second] = vi.mocked(uploadEvidence).mock.calls;
  expect(first[0]).toBe(id);
  expect(first[2]).toEqual({ expectedVersion: '0', caption: '原始材料说明' });
  expect(second.slice(0, 4)).toEqual(first.slice(0, 4));
});

it('keeps file and caption through a 409 parent refresh then submits the latest version with a new key', async () => {
  vi.mocked(uploadEvidence)
    .mockRejectedValueOnce(Object.assign(new Error('工单已更新'), { status: 409 }))
    .mockResolvedValueOnce({ ticket: { ...ticket, version: '3' }, evidence: saved });
  function Parent() {
    const [current, setCurrent] = useState<TicketSummary | undefined>(ticket);
    return (
      <SupportTicketEvidence
        id={id}
        ticket={current}
        refresh={() => {
          setCurrent(undefined);
          queueMicrotask(() => setCurrent({ ...ticket, version: '2' }));
        }}
      />
    );
  }
  render(<Parent />);
  await choose();
  submitUpload();
  await screen.findByText('工单已更新');
  expect(screen.getByLabelText('证据说明')).toHaveValue('原始材料说明');
  expect((screen.getByLabelText('证据文件') as HTMLInputElement).files?.[0]).toBe(original);
  await waitFor(() => expect(screen.getByRole('button', { name: '保存文件证据' })).toBeEnabled());
  submitUpload();
  await waitFor(() => expect(uploadEvidence).toHaveBeenCalledTimes(2));
  const [first, second] = vi.mocked(uploadEvidence).mock.calls;
  expect(second[1]).toBe(original);
  expect(second[2].expectedVersion).toBe('2');
  expect(second[3]).not.toBe(first[3]);
});

it('uses the server file limit before upload and keeps oversized input available for correction', async () => {
  render(<SupportTicketEvidence id={id} ticket={ticket} refresh={vi.fn()} />);
  await choose(new File([new Uint8Array(65)], 'large.bin'));
  submitUpload();
  await screen.findByText('请选择非空且不超过 64 字节 的文件');
  expect(uploadEvidence).not.toHaveBeenCalled();
  expect(screen.getByLabelText('证据说明')).toHaveValue('原始材料说明');
});

it('shows safe original metadata and verified downloads to a read-only user without an upload form', async () => {
  writable = false;
  const unsafeName = '<img src=x onerror=alert(1)>.bin';
  vi.mocked(readEvidence).mockResolvedValue({ ...listing, items: [{ ...saved, filename: unsafeName }] });
  const blob = new Blob(['原始材料']);
  vi.mocked(downloadEvidence).mockResolvedValue(blob);
  const { container } = render(<SupportTicketEvidence id={id} ticket={ticket} refresh={vi.fn()} />);
  await screen.findByText(unsafeName);
  expect(container.querySelector('img')).toBeNull();
  expect(screen.queryByLabelText('证据文件')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: `下载 ${unsafeName}` }));
  await waitFor(() => expect(downloadFile).toHaveBeenCalledWith(blob, unsafeName));
});

it('never saves a rejected download and aborts an in-flight file request on unmount', async () => {
  writable = false;
  vi.mocked(readEvidence).mockResolvedValue({ ...listing, items: [saved] });
  vi.mocked(downloadEvidence).mockRejectedValueOnce(new Error('文件摘要校验失败'));
  const { unmount } = render(<SupportTicketEvidence id={id} ticket={ticket} refresh={vi.fn()} />);
  await screen.findByText('原件.bin');
  fireEvent.click(screen.getByRole('button', { name: '下载 原件.bin' }));
  await screen.findByText('文件摘要校验失败');
  expect(downloadFile).not.toHaveBeenCalled();
  let finish!: (file: Blob) => void;
  vi.mocked(downloadEvidence).mockReturnValueOnce(
    new Promise((resolve) => {
      finish = resolve;
    }),
  );
  fireEvent.click(screen.getByRole('button', { name: '下载 原件.bin' }));
  const signal = vi.mocked(downloadEvidence).mock.calls[1][2];
  unmount();
  expect(signal.aborted).toBe(true);
  finish(new Blob(['原始材料']));
  await Promise.resolve();
  expect(downloadFile).not.toHaveBeenCalled();
});
