import { Plus, Trash2 } from 'lucide-react';
import { DEFAULT_REPEATABLE_LIMIT, REPEATABLE_FIELD_LABELS } from '../pageRepeatableFields';
import type { PageField } from '../pageSchema';

export function PageRepeatableEditor({
  field,
  onChange,
}: {
  field: PageField;
  onChange: (patch: Partial<PageField>) => void;
}) {
  const fields = field.itemFields ?? [];
  const title = field.label || field.key;
  const update = (index: number, patch: Partial<PageField>) =>
    onChange({ itemFields: fields.map((item, current) => (current === index ? { ...item, ...patch } : item)) });

  return (
    <fieldset className="page-repeatable-field">
      <legend>明细配置</legend>
      <label>
        最大条数
        <input
          aria-label={`${title} 最大条数`}
          type="number"
          min={1}
          max={Number.MAX_SAFE_INTEGER}
          step={1}
          value={field.maxItems ?? DEFAULT_REPEATABLE_LIMIT}
          onChange={(event) =>
            onChange({ maxItems: event.target.value === '' ? undefined : Number(event.target.value) })
          }
        />
      </label>
      {fields.map((item, index) => {
        const label = `${title} 子字段 ${index + 1}`;
        return (
          <div className="field-card" key={index}>
            <div className="inline-fields">
              <input
                aria-label={`${label}标识`}
                value={item.key}
                placeholder="子字段标识"
                onChange={(event) => update(index, { key: event.target.value })}
              />
              <input
                aria-label={`${label}名称`}
                value={item.label}
                placeholder="子字段名称"
                onChange={(event) => update(index, { label: event.target.value })}
              />
              <select
                aria-label={`${label}类型`}
                value={item.type}
                onChange={(event) =>
                  update(index, {
                    type: event.target.value as PageField['type'],
                    options: event.target.value === 'select' ? item.options : undefined,
                    itemOptionsModule: event.target.value === 'itemSelect' ? item.itemOptionsModule : undefined,
                    defaultValue: event.target.value === 'itemSelect' ? undefined : item.defaultValue,
                  })
                }
              >
                {Object.entries(REPEATABLE_FIELD_LABELS).map(([type, name]) => (
                  <option key={type} value={type}>
                    {name}
                  </option>
                ))}
              </select>
              <button
                type="button"
                className="icon-btn danger-text"
                aria-label={`删除${label}`}
                onClick={() => onChange({ itemFields: fields.filter((_, current) => current !== index) })}
              >
                <Trash2 size={14} />
              </button>
            </div>
            <label className="checkbox-label">
              <input
                type="checkbox"
                aria-label={`${label}必填`}
                checked={!!item.required}
                onChange={(event) => update(index, { required: event.target.checked })}
              />
              必填
            </label>
            {item.type === 'select' && (
              <input
                aria-label={`${label}选项`}
                placeholder="选项，用逗号分隔"
                value={(item.options ?? []).join(',')}
                onChange={(event) =>
                  update(index, {
                    options: event.target.value
                      .split(',')
                      .map((option) => option.trim())
                      .filter(Boolean),
                  })
                }
              />
            )}
            {item.type === 'itemSelect' && (
              <label>
                物品目录读取模块
                <input
                  aria-label={`${label}物品目录读取模块`}
                  value={item.itemOptionsModule ?? ''}
                  maxLength={200}
                  onChange={(event) => update(index, { itemOptionsModule: event.target.value.trim() })}
                />
              </label>
            )}
          </div>
        );
      })}
      <button
        type="button"
        className="outline"
        onClick={() => onChange({ itemFields: [...fields, { key: '', label: '', type: 'text' }] })}
      >
        <Plus size={14} />
        添加子字段
      </button>
    </fieldset>
  );
}
