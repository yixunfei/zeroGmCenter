import type { Dataset, ReadResult } from '../types';
import type { Question } from './types';

export const questionFixture: Question = {
  id: 12,
  gameId: 1,
  datasetId: 2,
  name: '活跃玩家',
  description: '运营日常查询',
  owner: 'operator',
  visibility: 'PROJECT',
  teamId: null,
  version: 3,
  editable: true,
  favorite: false,
  visualization: null,
  sharedVisualization: null,
  updatedAt: '2026-09-17T00:00:00Z',
  definition: {
    context: { environmentId: null, regionKey: null, channelKey: null, zoneId: null },
    fields: ['name', 'level'],
    filters: [],
    sort: [],
    limit: 20,
  },
  stamp: { datasetId: 2, routeId: 3, bindingId: 4, connectionId: 5, versions: { dataset: 0 } },
};
export const datasetFixture: Dataset = {
  id: 2,
  gameId: 1,
  key: 'players',
  name: '玩家目录',
  version: 0,
  fields: [
    { name: 'name', type: 'STRING', nullable: false },
    { name: 'level', type: 'INTEGER', nullable: false },
  ],
};
export const resultFixture: ReadResult = {
  fields: datasetFixture.fields,
  rows: [{ name: 'Ada', level: 10 }],
  truncated: false,
  completeness: 'COMPLETE',
  elapsedMs: 1,
};
