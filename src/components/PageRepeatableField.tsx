import { useState } from 'react';
import { DEFAULT_REPEATABLE_LIMIT, newRepeatableRow, repeatableRows } from '../pageRepeatableFields';
import type { PageField } from '../pageSchema';
import { PageInputField } from './PageInputField';
import { PageRemoteSelect } from './PageRemoteSelect';

export function PageRepeatableField({
  field,
  value,
  preview,
  onChange,
}: {
  field: PageField & { disabled: boolean };
  value: unknown;
  preview: boolean;
  onChange: (value: unknown) => void;
}) {
  const rows = repeatableRows(value) ?? [];
  const fields = field.itemFields ?? [];
  const [rowIds, setRowIds] = useState(() => rows.map(() => crypto.randomUUID()));
  const limit = field.maxItems ?? DEFAULT_REPEATABLE_LIMIT;
  return (
    <fieldset className="page-repeatable-field" disabled={field.disabled}>
      <legend>{field.label || field.key}</legend>
      {rows.map((row, index) => (
        <fieldset className="page-repeatable-row" key={rowIds[index]}>
          <legend>第 {index + 1} 行</legend>
          {fields.map((item) => {
            const props = {
              field: { ...item, disabled: field.disabled },
              value: row[item.key],
              onChange: (next: unknown) =>
                onChange(rows.map((value, rowIndex) => (rowIndex === index ? { ...row, [item.key]: next } : value))),
            };
            return item.type === 'itemSelect' ? (
              <PageRemoteSelect key={item.key} preview={preview} lazy {...props} />
            ) : (
              <PageInputField key={item.key} {...props} />
            );
          })}
          <button
            type="button"
            className="outline"
            onClick={() => {
              setRowIds((ids) => ids.filter((_, rowIndex) => rowIndex !== index));
              onChange(rows.filter((_, rowIndex) => rowIndex !== index));
            }}
          >
            删除第 {index + 1} 行
          </button>
        </fieldset>
      ))}
      <button
        type="button"
        className="outline"
        disabled={rows.length >= limit}
        onClick={() => {
          setRowIds((ids) => [...ids, crypto.randomUUID()]);
          onChange([...rows, newRepeatableRow(fields)]);
        }}
      >
        添加明细
      </button>
      {field.help && <small className="muted">{field.help}</small>}
    </fieldset>
  );
}
