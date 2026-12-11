import type { Aggregation, TimeBucket, TimeBucketUnit } from '../types';

export const timeBucketLabels: Record<TimeBucketUnit, string> = {
  MINUTE: '按分钟',
  HOUR: '按小时',
  DAY: '按天',
  WEEK: '按周',
  MONTH: '按月',
};

type Groups = Pick<Aggregation, 'groups' | 'timeBuckets'>;

export function timeBucketAt(value: Groups, field: string): TimeBucket | undefined {
  const buckets = value.timeBuckets;
  return buckets && Object.prototype.hasOwnProperty.call(buckets, field) ? buckets[field] : undefined;
}

export function withTimeBucket(value: Aggregation, field: string, bucket?: TimeBucket): Aggregation {
  const buckets = { ...value.timeBuckets };
  if (bucket) return { ...value, timeBuckets: { ...buckets, [field]: bucket } };
  delete buckets[field];
  return { ...value, timeBuckets: Object.keys(buckets).length ? buckets : undefined };
}

export function aggregationGroupsLabel(value: Groups): string {
  return (
    value.groups
      .map((field) => {
        const bucket = timeBucketAt(value, field);
        return bucket ? `${field}（${timeBucketLabels[bucket.unit]}，${bucket.timeZone}）` : field;
      })
      .join('、') || '整体统计'
  );
}
