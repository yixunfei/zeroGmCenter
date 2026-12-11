import type { ReadResult } from '../types';
import type { QuestionVisualization, Visibility } from '../questions/types';

/** Per-card override of the pinned query's parameters; mirrors DashboardContract.CardParams. */
export type CardParams = { filters?: Record<string, unknown>; context?: Record<string, unknown> } | null;

export type CardForm = {
  title: string;
  questionId: number;
  params: CardParams;
  visualization: QuestionVisualization;
};

export type DashboardForm = {
  name: string;
  description: string;
  gameId: number;
  visibility: Visibility;
  teamId: number | null;
  version: number;
  cards: CardForm[];
};

/** Per-card disclosure state; FORBIDDEN/DELETED cards carry no metadata at all. */
export type CardState = 'READABLE' | 'FORBIDDEN' | 'DELETED';

export type CardView = {
  id: number;
  position: number;
  state: CardState;
  title: string | null;
  questionId: number | null;
  questionVersion: number | null;
  questionName: string | null;
  visualization: QuestionVisualization | null;
  params: CardParams;
  latestVersion: number | null;
  metricLabels?: Record<string, string> | null;
};

export type Dashboard = {
  id: number;
  gameId: number;
  name: string;
  description: string;
  owner: string;
  visibility: Visibility;
  teamId: number | null;
  version: number;
  editable: boolean;
  cards: CardView[] | null;
  updatedAt: string;
};

export type DashboardCatalog = { items: Dashboard[]; page: number; hasMore: boolean };

export type CardStatus = 'OK' | 'FORBIDDEN' | 'DRIFTED' | 'DELETED' | 'FAILED' | 'TIMEOUT';

export type CardResult = {
  cardId: number;
  position: number;
  status: CardStatus;
  result: ReadResult | null;
  reason: string | null;
  latestVersion: number | null;
};

/** Results can only be displayed with the same game's board version. */
export type RefreshResult = { gameId: number; version: number; cards: CardResult[] };

/** Real reference counts of a saved question; shared with the delete guard's server truth. */
export type QuestionReferences = { dashboards: number; cards: number; activeSchedules: number };
