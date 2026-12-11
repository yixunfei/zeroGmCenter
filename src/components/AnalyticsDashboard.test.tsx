import { render, screen, fireEvent, waitFor, cleanup } from '@testing-library/react';
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest';
import { AnalyticsDashboard } from './AnalyticsDashboard';
import { getAnalytics } from '../adminApi';
import { NoticeProvider } from '../notifications';

vi.mock('../adminApi', () => ({ getAnalytics: vi.fn() }));
const mockedGetAnalytics = vi.mocked(getAnalytics);

describe('AnalyticsDashboard', () => {
  beforeEach(() => {
    mockedGetAnalytics.mockImplementation(async (endpoint) => ({
      data: endpoint === 'revenue' ? { revenue: 12, arpu: 3, arppu: 4, ltv: 5, dailyRevenue: {} } : {},
    }));
  });
  afterEach(() => cleanup());
  it('renders empty states when analytics responses are empty', async () => {
    render(
      <NoticeProvider>
        <AnalyticsDashboard />
      </NoticeProvider>,
    );
    expect((await screen.findByText('暂无趋势数据')).textContent).toContain('暂无趋势数据');
    expect(screen.getByText('暂无 cohort 数据')).toBeTruthy();
  });
  it('reloads analytics with selected filters and exports CSV', async () => {
    render(
      <NoticeProvider>
        <AnalyticsDashboard />
      </NoticeProvider>,
    );
    await screen.findByText('暂无趋势数据');
    const channels = screen.getAllByPlaceholderText('全部渠道');
    fireEvent.change(channels[channels.length - 1], { target: { value: 'web' } });
    const regions = screen.getAllByPlaceholderText('全部区域');
    fireEvent.change(regions[regions.length - 1], { target: { value: 'US' } });
    fireEvent.change(screen.getByLabelText('粒度'), { target: { value: 'week' } });
    fireEvent.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() =>
      expect(
        mockedGetAnalytics.mock.calls.some(
          ([endpoint, query]) =>
            endpoint === 'revenue' && query.channel === 'web' && query.region === 'US' && query.granularity === 'week',
        ),
      ).toBe(true),
    );
    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test');
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined);
    fireEvent.click(screen.getByRole('button', { name: /导出 CSV/ }));
    expect(createUrl).toHaveBeenCalled();
    expect(click).toHaveBeenCalled();
    createUrl.mockRestore();
    click.mockRestore();
  });
});
