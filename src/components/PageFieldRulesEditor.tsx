import { FIELD_RULES } from '../pageFormRules';
import type { Condition, PageField } from '../pageSchema';
import { booleanChoice, multipleChoice } from '../pageChoiceFields';

const labels = { visibleWhen: '显示条件', disabledWhen: '禁用条件', requiredWhen: '必填条件' };
const operators: Record<Condition['op'], string> = {
  eq: '等于',
  ne: '不等于',
  in: '属于列表',
  notIn: '不属于列表',
  empty: '为空',
  notEmpty: '有值',
};

function RuleValue({
  rule,
  source,
  label,
  onChange,
}: {
  rule: Condition;
  source?: PageField;
  label: string;
  onChange: (value: unknown) => void;
}) {
  if (rule.op === 'empty' || rule.op === 'notEmpty') return null;
  const list = rule.op === 'in' || rule.op === 'notIn';
  const convert = (value: string) => {
    if (source?.type === 'number' && value !== '' && Number.isFinite(Number(value))) return Number(value);
    if (source?.type === 'integer' && value !== '' && Number.isSafeInteger(Number(value))) return Number(value);
    if (booleanChoice(source?.type)) return value === 'true';
    return value;
  };
  const toggle = booleanChoice(source?.type);
  if (!list && (toggle || source?.type === 'select' || source?.type === 'radio')) {
    const options = toggle ? ['false', 'true'] : (source?.options ?? []);
    const [off, on] = source?.type === 'switch' ? ['关闭', '开启'] : ['未勾选', '已勾选'];
    return (
      <select aria-label={label} value={String(rule.value ?? '')} onChange={(e) => onChange(convert(e.target.value))}>
        {!toggle && <option value="">请选择</option>}
        {options.map((option) => (
          <option key={option} value={option}>
            {toggle ? (option === 'true' ? on : off) : option}
          </option>
        ))}
      </select>
    );
  }
  return (
    <input
      aria-label={label}
      type={!list && (source?.type === 'number' || source?.type === 'integer') ? 'number' : 'text'}
      step="any"
      placeholder={list ? '逗号分隔的值' : '比较值'}
      value={Array.isArray(rule.value) ? rule.value.join(',') : String(rule.value ?? '')}
      onChange={(e) =>
        onChange(list ? e.target.value.split(',').map((value) => convert(value.trim())) : convert(e.target.value))
      }
    />
  );
}

export function PageFieldRulesEditor({
  field,
  siblings,
  onChange,
}: {
  field: PageField;
  siblings: PageField[];
  onChange: (patch: Partial<PageField>) => void;
}) {
  const options = siblings.filter(
    (candidate) => candidate.key && candidate.key !== field.key && candidate.type !== 'password',
  );
  if (!options.length && !FIELD_RULES.some((key) => field[key])) return null;
  return (
    <details>
      <summary>字段联动</summary>
      {FIELD_RULES.map((key) => {
        const rule = field[key];
        const label = `${field.label || field.key} ${labels[key]}`;
        const source = options.find((option) => option.key === rule?.field);
        const choices = Object.entries(operators).filter(([op]) => {
          if (source?.type === 'dateRange' || source?.type === 'repeatable' || source?.type === 'attachment')
            return op === 'empty' || op === 'notEmpty';
          return !multipleChoice(source?.type) || (op !== 'eq' && op !== 'ne');
        });
        return (
          <fieldset className="field-card" key={key}>
            <legend>{labels[key]}</legend>
            <select
              aria-label={`${label}字段`}
              value={rule?.field ?? ''}
              onChange={(event) => {
                const source = options.find((option) => option.key === event.target.value);
                onChange({ [key]: source && { field: source.key, op: 'notEmpty' } });
              }}
            >
              <option value="">无条件</option>
              {rule?.field && !options.some((option) => option.key === rule.field) && (
                <option value={rule.field} disabled>
                  {rule.field}（不可用）
                </option>
              )}
              {options.map((option) => (
                <option key={option.key} value={option.key}>
                  {option.label || option.key}
                </option>
              ))}
            </select>
            {rule && (
              <>
                <select
                  aria-label={`${label}运算符`}
                  value={rule.op}
                  onChange={(event) => {
                    const op = event.target.value as Condition['op'];
                    const value = op === 'in' || op === 'notIn' ? [] : booleanChoice(source?.type) ? false : '';
                    onChange({
                      [key]: { ...rule, op, value: op === 'empty' || op === 'notEmpty' ? undefined : value },
                    });
                  }}
                >
                  {choices.map(([value, title]) => (
                    <option key={value} value={value}>
                      {title}
                    </option>
                  ))}
                </select>
                <RuleValue
                  rule={rule}
                  source={source}
                  label={`${label}值`}
                  onChange={(value) => onChange({ [key]: { ...rule, value } })}
                />
              </>
            )}
          </fieldset>
        );
      })}
    </details>
  );
}
