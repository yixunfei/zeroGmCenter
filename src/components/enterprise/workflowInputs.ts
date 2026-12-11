export type ScalarType = 'TEXT' | 'NUMBER' | 'BOOLEAN' | 'NULL';
export type WorkflowValueType = ScalarType | 'STRUCTURE';

export function workflowValue(type: WorkflowValueType, value: string): unknown {
  if (type === 'NULL') return null;
  if (type === 'BOOLEAN') return value === 'true';
  if (type === 'TEXT') return value;
  if (type === 'STRUCTURE') {
    const parsed: unknown = JSON.parse(value);
    if (!parsed || typeof parsed !== 'object') throw new Error('结构值需要数组或对象');
    return parsed;
  }
  if (!value.trim() || !Number.isFinite(Number(value))) throw new Error('请输入有效的数字');
  return Number(value);
}
