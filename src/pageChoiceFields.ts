import type { FieldType, PageField } from './pageSchema';

export const multipleChoice = (type?: FieldType) => type === 'multiSelect' || type === 'checkboxGroup';
export const booleanChoice = (type?: FieldType) => type === 'checkbox' || type === 'switch';
export const staticChoice = (type?: FieldType) => type === 'select' || type === 'radio' || multipleChoice(type);

export function choiceFieldError(field: PageField) {
  const label = field.label || field.key;
  const value = field.defaultValue;
  if (field.type === 'switch' && value != null && typeof value !== 'boolean') return `${label}的开关默认值无效`;
  if (field.type !== 'radio' && !multipleChoice(field.type)) return;
  const options = field.options;
  if (
    !Array.isArray(options) ||
    !options.length ||
    new Set(options).size !== options.length ||
    options.some((item) => typeof item !== 'string' || !item.trim())
  )
    return `${label}需要有效且不重复的选项`;
  if (value == null || value === '') return;
  if (multipleChoice(field.type)) {
    if (!Array.isArray(value) || new Set(value).size !== value.length || value.some((item) => !options.includes(item)))
      return `${label}的默认选项无效`;
  } else if (typeof value !== 'string' || !options.includes(value)) {
    return `${label}的默认选项无效`;
  }
}
