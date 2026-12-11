import type { PageField, PageFieldRemote } from '../pageSchema';

const optionDefaults = { moduleKey: '', parameter: 'q', path: 'items', valueField: 'id', labelField: 'name' };
const validationDefaults = { moduleKey: '', parameter: 'value', path: 'valid' };

export function PageFieldRemoteEditor({
  field,
  fields,
  onChange,
}: {
  field: PageField;
  fields: PageField[];
  onChange: (remote?: PageFieldRemote) => void;
}) {
  const remote = field.remote;
  if (field.type === 'attachment' || (field.type === 'password' && !remote)) return null;
  const title = field.label || field.key;
  function change<K extends keyof PageFieldRemote>(key: K, value: PageFieldRemote[K]) {
    const next = { ...remote, [key]: value };
    onChange(next.options || next.validation ? next : undefined);
  }

  return (
    <details>
      <summary>远程选项和校验</summary>
      {(field.type === 'select' || field.type === 'treeSelect') && (
        <label className="checkbox-label">
          <input
            type="checkbox"
            aria-label={`${title} 远程选项`}
            checked={!!remote?.options}
            onChange={(event) =>
              change(
                'options',
                event.target.checked
                  ? { ...optionDefaults, parentField: field.type === 'treeSelect' ? 'parentId' : undefined }
                  : undefined,
              )
            }
          />
          远程选项
        </label>
      )}
      {remote?.options && (
        <fieldset className="field-card">
          <legend>选项接口</legend>
          {(['moduleKey', 'parameter', 'path', 'valueField', 'labelField'] as const).map((key) => {
            const labels = {
              moduleKey: '选项模块',
              parameter: '选项请求参数',
              path: '选项列表路径',
              valueField: '选项值字段',
              labelField: '选项名称字段',
            };
            return (
              <label key={key}>
                {labels[key]}
                <input
                  aria-label={`${title} ${labels[key]}`}
                  maxLength={200}
                  value={remote.options?.[key] ?? ''}
                  onChange={(event) => change('options', { ...remote.options!, [key]: event.target.value })}
                />
              </label>
            );
          })}
          {field.type === 'treeSelect' && (
            <label>
              父节点字段
              <input
                aria-label={`${title} 父节点字段`}
                maxLength={200}
                value={remote.options.parentField ?? ''}
                onChange={(event) => change('options', { ...remote.options!, parentField: event.target.value })}
              />
            </label>
          )}
          <label>
            选项输入来源
            <select
              aria-label={`${title} 选项输入来源`}
              value={remote.options.fromField ?? ''}
              onChange={(event) =>
                change('options', { ...remote.options!, fromField: event.target.value || undefined })
              }
            >
              <option value="">搜索输入</option>
              {fields
                .filter(
                  (item) =>
                    item.key && item.key !== field.key && item.type !== 'password' && item.type !== 'attachment',
                )
                .map((item) => (
                  <option key={item.key} value={item.key}>
                    {item.label || item.key}
                  </option>
                ))}
            </select>
          </label>
        </fieldset>
      )}
      {field.type !== 'password' && (
        <label className="checkbox-label">
          <input
            type="checkbox"
            aria-label={`${title} 提交前远程校验`}
            checked={!!remote?.validation}
            onChange={(event) => change('validation', event.target.checked ? validationDefaults : undefined)}
          />
          提交前远程校验
        </label>
      )}
      {remote?.validation && (
        <fieldset className="field-card">
          <legend>校验接口</legend>
          {(['moduleKey', 'parameter', 'path'] as const).map((key) => {
            const labels = { moduleKey: '校验模块', parameter: '校验请求参数', path: '布尔结果路径' };
            return (
              <label key={key}>
                {labels[key]}
                <input
                  aria-label={`${title} ${labels[key]}`}
                  maxLength={200}
                  value={remote.validation?.[key] ?? ''}
                  onChange={(event) => change('validation', { ...remote.validation!, [key]: event.target.value })}
                />
              </label>
            );
          })}
        </fieldset>
      )}
    </details>
  );
}
