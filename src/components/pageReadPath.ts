export function readPagePath(value: unknown, path?: string): unknown {
  return path
    ? path
        .split('.')
        .reduce<unknown>(
          (current, key) =>
            current && typeof current === 'object' && Object.prototype.hasOwnProperty.call(current, key)
              ? (current as Record<string, unknown>)[key]
              : undefined,
          value,
        )
    : value;
}
