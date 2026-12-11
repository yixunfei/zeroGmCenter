import type { RelativeTime, TimeBucketUnit } from '../types';
import { calendarUnits, relativeTimeModes, relativeTimeUnits, rollingUnits } from './relativeTime';
import { ianaTimeZones } from './timeZones';

export function RelativeTimeEditor({
  label,
  value,
  onChange,
}: {
  label: string;
  value: RelativeTime;
  onChange: (value: RelativeTime) => void;
}) {
  const rolling = value.mode === 'ROLLING';
  const units = rolling ? rollingUnits : calendarUnits;

  function setMode(mode: RelativeTime['mode']) {
    const options = mode === 'ROLLING' ? rollingUnits : calendarUnits;
    onChange({
      mode,
      unit: options.includes(value.unit) ? value.unit : 'DAY',
      amount: mode === 'CURRENT_CALENDAR' || rolling ? 1 : value.amount,
      timeZone: mode === 'ROLLING' ? 'UTC' : value.timeZone,
    });
  }

  return (
    <div className="dp-relative-time" role="group" aria-label={label}>
      <label>
        方式
        <select
          aria-label={`${label}方式`}
          value={value.mode}
          onChange={(event) => setMode(event.target.value as RelativeTime['mode'])}
        >
          {Object.entries(relativeTimeModes).map(([mode, name]) => (
            <option key={mode} value={mode}>
              {name}
            </option>
          ))}
        </select>
      </label>
      {value.mode !== 'CURRENT_CALENDAR' && (
        <label>
          数量
          <input
            type="number"
            min={1}
            max={365}
            step={1}
            required
            aria-label={`${label}数量`}
            value={value.amount || ''}
            onChange={(event) => onChange({ ...value, amount: Number(event.target.value) })}
          />
        </label>
      )}
      <label>
        单位
        <select
          aria-label={`${label}单位`}
          value={value.unit}
          onChange={(event) => onChange({ ...value, unit: event.target.value as TimeBucketUnit })}
        >
          {units.map((unit) => (
            <option key={unit} value={unit}>
              {relativeTimeUnits[unit]}
            </option>
          ))}
        </select>
      </label>
      {!rolling && (
        <label>
          时区
          <select
            aria-label={`${label}时区`}
            value={value.timeZone}
            onChange={(event) => onChange({ ...value, timeZone: event.target.value })}
          >
            {!ianaTimeZones.includes(value.timeZone) && <option>{value.timeZone}</option>}
            {ianaTimeZones.map((zone) => (
              <option key={zone}>{zone}</option>
            ))}
          </select>
        </label>
      )}
    </div>
  );
}
