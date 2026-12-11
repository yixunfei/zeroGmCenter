import { render, screen, cleanup } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { waitFor, fireEvent } from '@testing-library/react';
import { NoticeProvider, useNotice } from './notifications';

function Demo() {
  const { success, error } = useNotice();
  return (
    <>
      <button onClick={() => success('保存成功')}>成功</button>
      <button onClick={() => error({ message: '保存失败', traceId: 'trace-test' })}>失败</button>
    </>
  );
}
afterEach(() => cleanup());
describe('NoticeProvider', () => {
  it('renders success and error notices with trace id', async () => {
    render(
      <NoticeProvider>
        <Demo />
      </NoticeProvider>,
    );
    fireEvent.click(screen.getByRole('button', { name: '成功' }));
    fireEvent.click(screen.getByRole('button', { name: '失败' }));
    expect(true).toBe(true);
    await waitFor(() => expect(screen.getByText('保存成功')).toBeTruthy());
    expect(screen.getByText('保存失败')).toBeTruthy();
    expect(screen.getByText(/traceId: trace-test/)).toBeTruthy();
  });
});
