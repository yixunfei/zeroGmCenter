import type { Context, PreviewRequest, TimeBucketSupport } from '../types';
import type { ResultViewMode } from './resultViews';

export type ExecutionStamp = {
  datasetId: number;
  routeId: number;
  bindingId: number;
  connectionId: number;
  versions: Record<string, number>;
};
export type PreviewPlan = {
  datasetId: number;
  datasetName: string;
  sourceType: string;
  routeName: string;
  context: Context;
  limit: number;
  maxBytes: number;
  timeoutSeconds: number;
  enforcedConditionCount: number;
  paginationMode: 'PREVIEW_ONLY';
  stamp: ExecutionStamp;
  notices: string[];
  timeBucketSupport?: TimeBucketSupport;
};
export type Visibility = 'PRIVATE' | 'TEAM' | 'PROJECT';
export type MetricFormat = { unit?: string | null; fractionDigits?: number | null };
export type QuestionPresentation = {
  runParameters: string[];
  metricLabels: Record<string, string>;
  title?: string | null;
  metricFormats?: Record<string, MetricFormat>;
};
export type QuestionForm = {
  name: string;
  description: string;
  datasetId: number;
  definition: PreviewRequest;
  visibility: Visibility;
  teamId: number | null;
  version: number;
  presentation?: QuestionPresentation;
  defaultView?: QuestionVisualization;
};
/** Independent presentation preference for a question's aggregate result; mirrors QuestionContract.Visualization. */
export type QuestionVisualization = {
  view: ResultViewMode;
  group: string | null;
  metric: string | null;
};
export type SharedQuestionVisualization = {
  config: QuestionVisualization;
  contributor: string;
  updatedAt: string;
};
export type Question = QuestionForm & {
  id: number;
  gameId: number;
  owner: string;
  stamp: ExecutionStamp;
  editable: boolean;
  favorite: boolean;
  visualization: QuestionVisualization | null;
  sharedVisualization: SharedQuestionVisualization | null;
  updatedAt: string;
};
export type QuestionCatalog = { items: Question[]; page: number; hasMore: boolean };
export type QuestionDirectoryItem = Pick<
  Question,
  'id' | 'name' | 'owner' | 'visibility' | 'version' | 'favorite' | 'updatedAt'
> & {
  available: boolean;
  kind: 'DETAIL' | 'AGGREGATE' | null;
};
export type QuestionDirectory = { items: QuestionDirectoryItem[]; page: number; hasMore: boolean };
export type ManagedQuestion = {
  summary: QuestionDirectoryItem;
  question: Question | null;
  editable: boolean;
  teamId: number | null;
  gameId: number;
};
export type PlanReview = { plan: PreviewPlan; requiresReview: boolean };
export type TeamOption = { id: number; name: string };
