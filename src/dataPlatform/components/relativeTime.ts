import type { RelativeTime, TimeBucketUnit } from '../types';

export const relativeTimeModes: Record<RelativeTime['mode'], string> = {
  ROLLING: '最近时长',
  PREVIOUS_CALENDAR: '此前完整日历周期',
  CURRENT_CALENDAR: '当前日历周期',
};

export const relativeTimeUnits: Record<TimeBucketUnit, string> = {
  MINUTE: '分钟',
  HOUR: '小时',
  DAY: '天',
  WEEK: '周',
  MONTH: '月',
};

export const rollingUnits: TimeBucketUnit[] = ['MINUTE', 'HOUR', 'DAY', 'WEEK'];
export const calendarUnits: TimeBucketUnit[] = ['DAY', 'WEEK', 'MONTH'];
export const defaultRelativeTime: RelativeTime = { mode: 'ROLLING', amount: 24, unit: 'HOUR', timeZone: 'UTC' };

export function relativeTimeLabel(time: RelativeTime) {
  const unit = relativeTimeUnits[time.unit];
  if (time.mode === 'ROLLING') return `最近 ${time.amount} ${unit}`;
  const period =
    time.mode === 'CURRENT_CALENDAR' ? `当前${unit === '天' ? '日' : unit}` : `此前 ${time.amount} 个完整${unit}`;
  return `${period}（${time.timeZone}）`;
}
