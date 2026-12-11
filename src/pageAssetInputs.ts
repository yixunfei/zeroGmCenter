import type { PageAssetInput, PageComponent, PageSchema } from './pageSchema';
import { componentEntries } from './pageTree';

export type PageAssetInputValue = string | number | boolean;
export type PageAssetInputOption = PageAssetInput & { value: PageAssetInputValue };
const inputKey = ({ componentId, field }: Pick<PageAssetInput, 'componentId' | 'field'>) =>
  JSON.stringify([componentId, field]);
const scalar = (value: unknown): value is PageAssetInputValue =>
  typeof value === 'string' || typeof value === 'boolean' || (typeof value === 'number' && Number.isFinite(value));

export function pageAssetInputOptions(schema: PageSchema): PageAssetInputOption[] {
  return componentEntries(schema.components).flatMap(({ component }) => {
    if (component.dataSource?.type !== 'query') return [];
    return Object.entries(component.dataSource.queryFilters ?? {}).flatMap(([field, binding]) =>
      binding.source === 'static' && scalar(binding.value)
        ? [
            {
              componentId: component.id,
              field,
              label: `${component.title || component.id} · ${field}`,
              value: binding.value,
            },
          ]
        : [],
    );
  });
}

export function resolvePageAssetInputs(schema: PageSchema) {
  const options = new Map(pageAssetInputOptions(schema).map((input) => [inputKey(input), input]));
  return (schema.assetInputs ?? []).map((input) => {
    const option = options.get(inputKey(input));
    if (!option) throw new Error(`模板输入不存在（${input.label}）`);
    return { ...input, value: option.value };
  });
}

export function materializePageAssetInputs(
  schema: PageSchema,
  values: Record<string, PageAssetInputValue>,
): PageSchema {
  const inputs = resolvePageAssetInputs(schema);
  const overrides = new Map<string, PageAssetInputValue>();
  for (const input of inputs) {
    const value = Object.prototype.hasOwnProperty.call(values, inputKey(input)) ? values[inputKey(input)] : input.value;
    if (typeof value !== typeof input.value || value === '' || (typeof value === 'number' && !Number.isFinite(value)))
      throw new Error(`请填写模板输入（${input.label}）`);
    overrides.set(inputKey(input), value);
  }
  function materialize(component: PageComponent): PageComponent {
    const queryFilters = component.dataSource?.queryFilters;
    return {
      ...component,
      ...(queryFilters && {
        dataSource: {
          ...component.dataSource!,
          queryFilters: Object.fromEntries(
            Object.entries(queryFilters).map(([field, binding]) => {
              const value = overrides.get(inputKey({ componentId: component.id, field }));
              return [field, value === undefined ? binding : { ...binding, value }];
            }),
          ),
        },
      }),
      ...(component.children && { children: component.children.map(materialize) }),
    };
  }
  const { assetInputs: _inputs, ...content } = schema;
  return inputs.length ? { ...content, components: content.components.map(materialize) } : content;
}

export const pageAssetInputKey = inputKey;
