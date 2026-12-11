import { useCallback } from 'react';
import { listCommandDefinitions, type CommandDefinition } from '../enterpriseApi';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { useRemote } from '../dataPlatform/useRemote';
import type { PageComponent, PageField } from '../pageSchema';

function formFields(command: CommandDefinition): PageField[] {
  try {
    const schema = JSON.parse(command.inputSchemaJson) as {
      required?: string[];
      properties?: Record<
        string,
        {
          title?: string;
          type?: string;
          enum?: unknown[];
          items?: { type?: string; enum?: unknown[] };
          sensitive?: boolean;
          'x-sensitive'?: boolean;
          'x-gmweb-attachment'?: boolean;
        }
      >;
    };
    return Object.entries(schema.properties ?? {}).flatMap(([key, property]): PageField[] => {
      if (!property) return [];
      const sensitive = property.sensitive || property['x-sensitive'];
      const field = { key, label: property.title || key, required: schema.required?.includes(key) };
      if (property.type === 'string' && property['x-gmweb-attachment'] === true)
        return [{ ...field, type: 'attachment' }];
      if (property.type === 'array' && !sensitive && property.items?.type === 'string') {
        const options = property.items.enum;
        if (options?.length && options.every((item): item is string => typeof item === 'string' && !!item.trim()))
          return [{ ...field, type: 'multiSelect', options }];
      }
      if (!['string', 'number', 'integer', 'boolean'].includes(property.type ?? '')) return [];
      const options = property.enum?.filter((option): option is string => typeof option === 'string');
      const type = sensitive
        ? 'password'
        : options?.length
          ? 'select'
          : property.type === 'number' || property.type === 'integer'
            ? 'number'
            : property.type === 'boolean'
              ? 'checkbox'
              : 'text';
      return [{ ...field, type, options }];
    });
  } catch {
    return [];
  }
}

export function PageCommandBinding({
  component,
  onChange,
}: {
  component: PageComponent;
  onChange: (component: PageComponent) => void;
}) {
  const commands = useRemote(useCallback(() => listCommandDefinitions(), []));
  const options = commands.value?.filter(({ status }) => status === 'PUBLISHED') ?? [];
  const source = component.dataSource;
  const value = source?.commandKey ? `${source.commandKey}:${source.version}` : '';
  const optionValue = (command: CommandDefinition) => `${command.commandKey}:${command.version}`;
  function pick(selection: string) {
    const command = options.find((option) => optionValue(option) === selection);
    if (!command) return;
    const fields = formFields(command);
    onChange({
      ...component,
      dataPath: undefined,
      dataSource: {
        type: 'command',
        commandKey: command.commandKey,
        commandName: command.name,
        version: command.version,
      },
      fields: component.type === 'form' && fields.length ? fields : component.fields,
    });
  }
  return (
    <>
      <label>
        已发布命令
        <select
          aria-label="已发布命令"
          value={value}
          disabled={commands.busy}
          onChange={(event) => pick(event.target.value)}
        >
          <option value="" disabled>
            请选择
          </option>
          {value && !options.some((option) => optionValue(option) === value) && (
            <option value={value}>
              {source?.commandName || source?.commandKey} · 版本 {source?.version}
            </option>
          )}
          {options.map((command) => (
            <option key={command.id} value={optionValue(command)}>
              {command.name} · 版本 {command.version}
            </option>
          ))}
        </select>
      </label>
      <StatusMessage busy={commands.busy} error={commands.error} retry={commands.refresh} />
    </>
  );
}
