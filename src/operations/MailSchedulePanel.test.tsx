import { render, screen, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { NoticeProvider } from '../notifications';
import { MailSchedulePanel } from './MailSchedulePanel';
import { listMailRecords } from './operationsApi';

vi.mock('./operationsApi', async (original) => ({
  ...(await original<typeof import('./operationsApi')>()),
  listMailRecords: vi.fn(),
}));

it('shows the original delivery key for manual review and keeps cancel available for scheduled mail', async () => {
  vi.mocked(listMailRecords).mockResolvedValue([
    { id: 1, title: '待查投递', status: 'MANUAL_REVIEW', idempotencyKey: 'original-mail-key' },
    { id: 2, title: '后续投递', status: 'SCHEDULED', idempotencyKey: 'later-mail-key' },
  ]);
  render(
    <NoticeProvider>
      <MailSchedulePanel />
    </NoticeProvider>,
  );
  const review = await screen.findByRole('row', { name: /待查投递/ });
  expect(within(review).getByText('待核对')).toBeTruthy();
  expect(within(review).getByText('original-mail-key')).toBeTruthy();
  expect(within(review).queryByRole('button', { name: '取消定时' })).toBeNull();
  const scheduled = screen.getByRole('row', { name: /后续投递/ });
  expect(within(scheduled).getByRole('button', { name: '取消定时' })).toBeTruthy();
  expect(within(scheduled).queryByText('later-mail-key')).toBeNull();
});
