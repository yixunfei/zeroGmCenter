import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { FilterEditor } from './FilterEditor';
import type { Filter } from '../types';
import { useState } from 'react';

afterEach(cleanup);

it('renders datetimes in local time and sends an explicit UTC instant', () => {
  const onChange = vi.fn();
  const local = new Date(2026, 8, 17, 14, 25);
  render(
    <FilterEditor
      fields={[{ name: 'created_at', type: 'DATETIME', nullable: true }]}
      value={[{ field: 'created_at', operator: 'EQ', value: local.toISOString() }]}
      onChange={onChange}
    />,
  );
  const input = screen.getByLabelText('筛选条件值 1') as HTMLInputElement;
  expect(input.value).toBe('2026-09-17T14:25');
  fireEvent.change(input, { target: { value: '2026-09-18T16:45' } });
  expect(onChange).toHaveBeenCalledWith([
    { field: 'created_at', operator: 'EQ', value: new Date(2026, 8, 18, 16, 45).toISOString() },
  ]);
});

it('provides explicit null conditions without a freeform query editor', () => {
  const onChange = vi.fn();
  render(
    <FilterEditor
      fields={[{ name: 'name', type: 'STRING', nullable: true }]}
      value={[{ field: 'name', operator: 'IS_NULL', value: '' }]}
      onChange={onChange}
    />,
  );
  expect(screen.queryByLabelText('筛选条件值 1')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '移除筛选条件 1' }));
  expect(onChange).toHaveBeenCalledWith([]);
});

it('discards an unused filter value and lets a boolean selection be cleared', () => {
  const onChange = vi.fn();
  render(
    <FilterEditor
      fields={[{ name: 'online', type: 'BOOLEAN', nullable: true }]}
      value={[{ field: 'online', operator: 'EQ', value: true }]}
      onChange={onChange}
    />,
  );
  fireEvent.change(screen.getByLabelText('筛选条件值 1'), { target: { value: '' } });
  expect(onChange).toHaveBeenLastCalledWith([{ field: 'online', operator: 'EQ', value: '' }]);
  fireEvent.change(screen.getByLabelText('筛选条件比较 1'), { target: { value: 'IS_NULL' } });
  expect(onChange).toHaveBeenLastCalledWith([{ field: 'online', operator: 'IS_NULL', value: null }]);
});

it('edits a calendar window and removes its policy when changing fields', () => {
  const onChange = vi.fn();
  function Editor() {
    const [filters, setFilters] = useState<Filter[]>([{ field: 'created_at', operator: 'EQ', value: '' }]);
    return (
      <FilterEditor
        allowRelativeTime
        fields={[
          { name: 'created_at', type: 'DATETIME', nullable: true },
          { name: 'name', type: 'STRING', nullable: false },
        ]}
        value={filters}
        onChange={(next) => {
          onChange(next);
          setFilters(next);
        }}
      />
    );
  }
  render(<Editor />);
  fireEvent.change(screen.getByLabelText('筛选条件比较 1'), { target: { value: 'IN_RELATIVE_TIME' } });
  fireEvent.change(screen.getByLabelText('筛选条件 1 相对时间方式'), { target: { value: 'PREVIOUS_CALENDAR' } });
  fireEvent.change(screen.getByLabelText('筛选条件 1 相对时间单位'), { target: { value: 'WEEK' } });
  fireEvent.change(screen.getByLabelText('筛选条件 1 相对时间数量'), { target: { value: '2' } });
  fireEvent.change(screen.getByLabelText('筛选条件 1 相对时间时区'), { target: { value: 'America/New_York' } });
  expect(onChange).toHaveBeenLastCalledWith([
    {
      field: 'created_at',
      operator: 'IN_RELATIVE_TIME',
      value: null,
      relativeTime: { mode: 'PREVIOUS_CALENDAR', unit: 'WEEK', amount: 2, timeZone: 'America/New_York' },
    },
  ]);
  fireEvent.change(screen.getByLabelText('筛选条件字段 1'), { target: { value: 'name' } });
  expect(onChange).toHaveBeenLastCalledWith([{ field: 'name', operator: 'EQ', value: '', relativeTime: undefined }]);
  expect(screen.queryByRole('option', { name: '相对时间' })).toBeNull();
});
