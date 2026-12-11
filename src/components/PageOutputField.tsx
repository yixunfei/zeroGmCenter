import type { PageComponent } from '../pageSchema';

type OutputReference = { componentId?: string; key?: string };

export function PageOutputField({
  label,
  reference,
  outputs,
  onChange,
}: {
  label: string;
  reference: OutputReference;
  outputs: PageComponent[];
  onChange: (reference: Required<OutputReference>) => void;
}) {
  const current = JSON.stringify([reference.componentId, reference.key]);
  return (
    <select
      aria-label={label}
      value={current}
      onChange={(event) => {
        const [componentId, key] = JSON.parse(event.target.value) as [string, string];
        onChange({ componentId, key });
      }}
    >
      {!outputs.some(
        (item) => item.id === reference.componentId && item.outputColumns?.includes(reference.key ?? ''),
      ) && (
        <option value={current} disabled>
          输出不可用
        </option>
      )}
      {outputs.flatMap((item) =>
        (item.outputColumns ?? []).map((column) => (
          <option key={JSON.stringify([item.id, column])} value={JSON.stringify([item.id, column])}>
            {item.title || item.id} · {column}
          </option>
        )),
      )}
    </select>
  );
}
