import { useCallback } from 'react';
import type { Aggregation, Context, TimeBucketUnit } from '../types';
import { useRemote } from '../useRemote';
import { StatusMessage } from '../components/Primitives';
import { ianaTimeZones } from '../components/timeZones';
import { previewPlan } from './api';
import { timeBucketAt, timeBucketLabels, withTimeBucket } from './timeBuckets';

function isCalendar(unit: TimeBucketUnit) {
  return unit === 'DAY' || unit === 'WEEK' || unit === 'MONTH';
}

export function TimeBucketEditor({
  datasetId,
  context,
  fields,
  value,
  onChange,
}: {
  datasetId: number;
  context: Context;
  fields: string[];
  value: Aggregation;
  onChange: (value: Aggregation) => void;
}) {
  const firstField = fields[0];
  const plan = useRemote(
    useCallback(
      () =>
        previewPlan(datasetId, {
          context,
          fields: [firstField],
          filters: [],
          sort: [],
          limit: 1,
        }),
      [datasetId, context, firstField],
    ),
  );
  const support = plan.value?.timeBucketSupport;
  const supported = support === 'CALENDAR_ZONES' || support === 'UTC_ONLY';
  const calendarZones = support === 'CALENDAR_ZONES';
  return (
    <div>
      <StatusMessage busy={plan.busy} error={plan.error} retry={plan.refresh} />
      {support === 'UNSUPPORTED' && <p className="dp-help">当前数据源不支持时间分桶。</p>}
      {support === 'UTC_ONLY' && <p className="dp-help">当前数据源的时间分桶使用 UTC。</p>}
      {calendarZones && <p className="dp-help">分钟和小时按 UTC 对齐。日、周、月可选择日历时区。</p>}
      {fields.map((field) => {
        const bucket = timeBucketAt(value, field);
        const showZone = supported && bucket && isCalendar(bucket.unit) && (calendarZones || bucket.timeZone !== 'UTC');
        const choices = calendarZones ? ianaTimeZones : ['UTC'];
        return (
          <div className="dq-sort-row" key={field}>
            <label>
              {field} 时间粒度
              <select
                aria-label={`时间粒度 ${field}`}
                value={bucket?.unit ?? ''}
                disabled={!supported && !bucket}
                onChange={(event) => {
                  const unit = event.target.value as TimeBucketUnit | '';
                  onChange(
                    withTimeBucket(
                      value,
                      field,
                      unit
                        ? {
                            unit,
                            timeZone: calendarZones && isCalendar(unit) ? (bucket?.timeZone ?? 'UTC') : 'UTC',
                          }
                        : undefined,
                    ),
                  );
                }}
              >
                <option value="">原始时间</option>
                {Object.entries(timeBucketLabels).map(([unit, label]) => (
                  <option key={unit} value={unit} disabled={!supported}>
                    {label}
                  </option>
                ))}
              </select>
            </label>
            {showZone && (
              <label>
                {field} 日历时区
                <select
                  aria-label={`日历时区 ${field}`}
                  value={bucket.timeZone}
                  onChange={(event) =>
                    onChange(withTimeBucket(value, field, { ...bucket, timeZone: event.target.value }))
                  }
                >
                  {!choices.includes(bucket.timeZone) && <option disabled>{bucket.timeZone}</option>}
                  {choices.map((zone) => (
                    <option key={zone}>{zone}</option>
                  ))}
                </select>
              </label>
            )}
          </div>
        );
      })}
    </div>
  );
}
