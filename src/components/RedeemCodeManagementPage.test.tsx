import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { RedeemCodeManagementPage } from './RedeemCodeManagementPage';
import { NoticeProvider } from '../notifications';
import { AuthProvider } from '../auth';
import { apiClient } from '../apiClient';

vi.mock('../apiClient', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../apiClient')>()),
  apiClient: vi.fn(),
}));
const client = vi.mocked(apiClient);
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});
describe('RedeemCodeManagementPage', () => {
  it('configures fixed or random codes and requires preview before create', async () => {
    client.mockResolvedValue({ data: [] } as any);
    render(
      <NoticeProvider>
        <AuthProvider>
          <RedeemCodeManagementPage />
        </AuthProvider>
      </NoticeProvider>,
    );
    fireEvent.change(await screen.findByPlaceholderText('夏日活动'), { target: { value: 'summer' } });
    fireEvent.change(screen.getByLabelText('奖励说明'), { target: { value: '金币 1000' } });
    fireEvent.click(screen.getByRole('button', { name: '预览规则' }));
    await waitFor(() =>
      expect(client).toHaveBeenCalledWith(
        '/api/redeem-codes/batches/preview',
        expect.objectContaining({ method: 'POST' }),
      ),
    );
    expect((screen.getByRole('button', { name: '确认创建' }) as HTMLButtonElement).disabled).toBe(false);
    fireEvent.change(screen.getByLabelText('奖励说明'), { target: { value: '金币 2000' } });
    expect((screen.getByRole('button', { name: '确认创建' }) as HTMLButtonElement).disabled).toBe(true);
    expect(screen.queryByLabelText(/JSON/i)).toBeNull();
  });
  it('reads CSV content and previews import data', async () => {
    client.mockImplementation(async (path: string) =>
      path.includes('/batches/import/preview')
        ? ({ data: { valid: true, quantity: 2, sampleCodes: ['A-1000', 'B-2000'], errors: [] } } as any)
        : ({ data: [] } as any),
    );
    render(
      <NoticeProvider>
        <AuthProvider>
          <RedeemCodeManagementPage />
        </AuthProvider>
      </NoticeProvider>,
    );
    fireEvent.change(await screen.findByPlaceholderText('夏日活动'), { target: { value: 'csv batch' } });
    fireEvent.change(screen.getByLabelText('奖励说明'), { target: { value: '金币 1000' } });
    fireEvent.change(screen.getByRole('combobox', { name: '兑换码类型' }), { target: { value: 'IMPORT' } });
    const file = new File(['A-1000\nB-2000\n'], 'codes.csv', { type: 'text/csv' });
    fireEvent.change(document.querySelector('input[type="file"]')!, { target: { files: [file] } });
    await waitFor(() => expect(screen.getByText(/codes.csv/)).toBeTruthy());
    fireEvent.click(screen.getByRole('button', { name: '预览规则' }));
    await waitFor(() =>
      expect(client).toHaveBeenCalledWith(
        '/api/redeem-codes/batches/import/preview',
        expect.objectContaining({ method: 'POST' }),
      ),
    );
    expect((screen.getByRole('button', { name: '确认导入' }) as HTMLButtonElement).disabled).toBe(false);
  });
});
