// @vitest-environment node
import { beforeEach, expect, it, vi } from 'vitest';
import { apiClient } from '../apiClient';
import { downloadEvidence, uploadEvidence, type SupportEvidence } from './supportEvidenceApi';

vi.mock('../apiClient', () => ({ apiClient: vi.fn() }));
const bytes = new Uint8Array([0, 255, 137, 80, 78, 71, 13, 10]);
const original = new Blob([bytes]);
const file: SupportEvidence = {
  id: '9007199254740995',
  filename: '原始.png',
  bytes: bytes.length,
  sha256: '452f890e7820fdd73011962f4849fc223ebef55e1143aa60f193a03968b0dc52',
  caption: '原始截图',
  uploadedBy: 'owner',
  createdAt: '',
};
beforeEach(() => {
  vi.resetAllMocks();
});

it('downloads only exact original bytes matching both recorded length and SHA-256', async () => {
  vi.mocked(apiClient).mockResolvedValue(original);
  const signal = new AbortController().signal;
  expect(await downloadEvidence('9007199254740993', file, signal)).toBe(original);
  expect(apiClient).toHaveBeenCalledWith(
    '/api/support-tickets/9007199254740993/evidence/9007199254740995/content',
    expect.objectContaining({ responseType: 'blob', signal, headers: { Accept: 'application/octet-stream' } }),
  );
  await expect(downloadEvidence('1', { ...file, bytes: 9 }, signal)).rejects.toThrow('文件长度校验失败');
  await expect(downloadEvidence('1', { ...file, sha256: '0'.repeat(64) }, signal)).rejects.toThrow('文件摘要校验失败');
});

it('does not return downloaded bytes after the caller is aborted', async () => {
  vi.mocked(apiClient).mockResolvedValue(original);
  const controller = new AbortController();
  controller.abort();
  await expect(downloadEvidence('1', file, controller.signal)).rejects.toMatchObject({ name: 'AbortError' });
});

it('uploads one original file and canonical string metadata using multipart without a manual content-type', async () => {
  vi.mocked(apiClient).mockResolvedValue({ data: {} });
  const upload = new File([bytes], '原始.png');
  const form = { expectedVersion: '9007199254740993', caption: '原始截图' };
  await uploadEvidence('9007199254740993', upload, form, 'evidence-upload-001');
  const [path, options] = vi.mocked(apiClient).mock.calls[0];
  expect(path).toBe('/api/support-tickets/9007199254740993/evidence');
  expect(options?.headers).toEqual({ 'Idempotency-Key': 'evidence-upload-001' });
  const data = options?.body as FormData;
  const posted = data.get('file') as File;
  expect(posted.name).toBe(upload.name);
  expect(new Uint8Array(await posted.arrayBuffer())).toEqual(bytes);
  expect(data.get('expectedVersion')).toBe(form.expectedVersion);
  expect(data.get('caption')).toBe(form.caption);
});
