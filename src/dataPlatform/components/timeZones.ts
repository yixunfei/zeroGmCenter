const supportedValuesOf = (Intl as typeof Intl & { supportedValuesOf?: (key: 'timeZone') => string[] })
  .supportedValuesOf;

export const ianaTimeZones = [
  ...new Set(['UTC', 'Asia/Shanghai', 'America/New_York', ...(supportedValuesOf?.('timeZone') ?? [])]),
];
