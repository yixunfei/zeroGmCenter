import { useCallback, useEffect, useRef, useState } from 'react';
import { AlertCircle, ArrowDown, ArrowUp, Plus, Save, Search, Trash2, X } from 'lucide-react';
import type { ApiError } from '../../apiClient';
import { useRemote } from '../useRemote';
import { EmptyState, InputField, StatusMessage } from '../components/Primitives';
import { groupFilters } from '../components/filterGroups';
import { getQuestion, questionCatalog, questionTeams } from '../questions/api';
import type { Aggregation, PreviewRequest } from '../types';
import type { Question, QuestionVisualization, TeamOption, Visibility } from '../questions/types';
import { deleteDashboard, getDashboard, saveDashboard } from './api';
import { CARD_STATE_LABELS } from './labels';
import type { CardForm, CardParams, Dashboard, DashboardForm } from './types';

const MAX_CARDS = 12;
const NUMERIC_PATTERN = /^\d+$/;
const CONTEXT_KEYS = [
  { key: 'environmentId', label: '环境ID', numeric: true },
  { key: 'regionKey', label: '地区', numeric: false },
  { key: 'channelKey', label: '渠道', numeric: false },
  { key: 'zoneId', label: '区服ID', numeric: true },
] as const;

/** Declared filters and aggregation of the pinned question: the only knobs a card may touch. */
export type QuestionMeta = { filters: { field: string; operator: string }[]; aggregation: Aggregation | null };

function filterParameters(definition: PreviewRequest) {
  const parameters = new Map<string, { field: string; operator: string }>();
  for (const { field, operator } of [...definition.filters, ...groupFilters(definition.filterGroup)]) {
    if (operator === 'IS_NULL' || operator === 'NOT_NULL' || operator === 'IN_RELATIVE_TIME') continue;
    if (!parameters.has(field)) parameters.set(field, { field, operator });
  }
  return [...parameters.values()];
}

type CardDraft = {
  key: number;
  questionId: number;
  title: string;
  filters: Record<string, string>;
  context: Record<string, string>;
  visualization: QuestionVisualization;
  /** Set for cards the editor may not read or whose question is gone: removable placeholders only. */
  blocked?: 'FORBIDDEN' | 'DELETED';
};

const emptyVisualization = (): QuestionVisualization => ({ view: 'table', group: null, metric: null });

let nextKey = 1;

/** Mirrors QuestionVisualizationContract so users get inline feedback before the server rejects a save. */
export function visualizationError(meta: QuestionMeta | undefined, viz: QuestionVisualization): string {
  if (!meta) return '';
  const metrics = meta.aggregation?.metrics ?? [];
  if (!metrics.length)
    return viz.view !== 'table' || viz.group || viz.metric ? '非聚合查询仅支持表格视图，且不能选择字段。' : '';
  if ((viz.view === 'bar' || viz.view === 'line') && (!viz.group || !viz.metric))
    return '图表视图需要选择分组轴与数值指标。';
  if (viz.group && !(meta.aggregation?.groups ?? []).includes(viz.group)) return '分组字段不在当前聚合定义中。';
  if (viz.metric) {
    const match = /^__gm_metric_(\d+)$/.exec(viz.metric);
    if (!match) return '指标必须是当前聚合的指标列（__gm_metric_N）。';
    if (Number(match[1]) >= metrics.length) return '指标索引超出当前聚合定义的指标数量。';
  }
  return '';
}

function buildParams(draft: CardDraft, meta?: QuestionMeta): CardParams {
  const filters = Object.fromEntries(
    Object.entries(draft.filters)
      .filter(([, value]) => value.trim() !== '')
      .map(([field, value]) => {
        const operator = meta?.filters.find((filter) => filter.field === field)?.operator;
        return [field, operator === 'IN' ? value.split(/\r?\n/) : value];
      }),
  );
  const context: Record<string, unknown> = {};
  for (const { key, numeric } of CONTEXT_KEYS) {
    const value = (draft.context[key] ?? '').trim();
    if (value !== '') context[key] = numeric ? Number(value) : value;
  }
  const hasFilters = Object.keys(filters).length > 0;
  const hasContext = Object.keys(context).length > 0;
  if (!hasFilters && !hasContext) return null;
  return { ...(hasFilters ? { filters } : {}), ...(hasContext ? { context } : {}) };
}

function draftFromCard(card: NonNullable<Dashboard['cards']>[number]): CardDraft {
  // Blocked cards carry no metadata from the server; they render as removable placeholders.
  if (card.state !== 'READABLE')
    return {
      key: nextKey++,
      questionId: 0,
      title: '',
      filters: {},
      context: {},
      visualization: emptyVisualization(),
      blocked: card.state,
    };
  const filters = Object.fromEntries(
    Object.entries(card.params?.filters ?? {}).map(([field, value]) => [
      field,
      Array.isArray(value) ? value.join('\n') : String(value),
    ]),
  );
  const context: Record<string, string> = {};
  if (card.params) {
    for (const [key, value] of Object.entries(card.params.context ?? {})) context[key] = String(value);
  }
  return {
    key: nextKey++,
    questionId: card.questionId ?? 0,
    title: card.title ?? '',
    filters,
    context,
    visualization: card.visualization ?? emptyVisualization(),
  };
}

/** Card drafts are added from the picker (one question per row); changing a question = remove + re-add. */
export function DashboardEditor({
  gameId,
  boardId,
  onSaved,
  onDeleted,
  onCancel,
}: {
  gameId: number;
  boardId?: number;
  onSaved: (board: Dashboard, active: boolean) => void;
  /** Only fires for existing boards; the delete zone never renders while creating. */
  onDeleted: (active: boolean) => void;
  onCancel: () => void;
}) {
  const editing = boardId !== undefined;
  const detail = useRemote(
    useCallback(() => (boardId === undefined ? Promise.resolve(null) : getDashboard(boardId)), [boardId]),
  );
  const editor = useRef<HTMLElement>(null);
  const metadataGeneration = useRef(0);
  const [baseVersion, setBaseVersion] = useState<number | null>(editing ? null : 0);
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [visibility, setVisibility] = useState<Visibility>('PRIVATE');
  const [teamId, setTeamId] = useState<number | null>(null);
  const [drafts, setDrafts] = useState<CardDraft[]>([]);
  const [metas, setMetas] = useState<Record<number, QuestionMeta>>({});
  const [formError, setFormError] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [versionConflict, setVersionConflict] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const busy = submitting || (editing && detail.busy);
  const mutationBlocked = baseVersion === null || busy || versionConflict;

  const loadMeta = useCallback(async (questionId: number) => {
    const generation = metadataGeneration.current;
    try {
      const question = await getQuestion(questionId);
      if (metadataGeneration.current !== generation || !editor.current) return;
      setMetas((current) => ({
        ...current,
        [questionId]: {
          filters: filterParameters(question.definition),
          aggregation: question.definition.aggregation ?? null,
        },
      }));
    } catch {
      if (metadataGeneration.current !== generation || !editor.current) return;
      setMetas((current) => ({ ...current, [questionId]: { filters: [], aggregation: null } }));
    }
  }, []);

  useEffect(() => {
    const loaded = detail.value;
    if (!loaded) return;
    metadataGeneration.current += 1;
    setMetas({});
    setName(loaded.name);
    setDescription(loaded.description ?? '');
    setVisibility(loaded.visibility);
    setTeamId(loaded.teamId);
    const cards = (loaded.cards ?? []).map(draftFromCard);
    setDrafts(cards);
    for (const card of cards) void loadMeta(card.questionId);
    setBaseVersion(loaded.version);
    setVersionConflict(false);
    setFormError('');
    setConfirmDelete(false);
  }, [detail.value, loadMeta]);

  const teams = useRemote(
    useCallback(async () => (visibility === 'TEAM' ? questionTeams(gameId) : []), [gameId, visibility]),
  );

  const patch = (key: number, changes: Partial<CardDraft>) =>
    setDrafts((current) => current.map((draft) => (draft.key === key ? { ...draft, ...changes } : draft)));

  const move = (index: number, offset: -1 | 1) =>
    setDrafts((current) => {
      const target = index + offset;
      if (target < 0 || target >= current.length) return current;
      const next = [...current];
      [next[index], next[target]] = [next[target], next[index]];
      return next;
    });

  const remove = (key: number) => setDrafts((current) => current.filter((draft) => draft.key !== key));

  const save = async () => {
    if (mutationBlocked) return;
    setFormError('');
    if (!name.trim()) return setFormError('请填写看板名称。');
    if (!drafts.length) return setFormError('至少添加一张卡片。');
    if (drafts.length > MAX_CARDS) return setFormError(`卡片数量超过上限 ${MAX_CARDS}，请合并或拆分看板。`);
    // Unreadable or dead cards cannot be re-saved: the server refuses them, so the editor must
    // remove them explicitly instead of silently dropping content.
    const blocked = drafts.find((draft) => draft.blocked);
    if (blocked) return setFormError('看板包含你无权读取或引用查询已删除的卡片，请先移除这些卡片再保存。');
    for (const draft of drafts) {
      if (!draft.title.trim()) return setFormError('每张卡片都需要标题。');
      const error = visualizationError(metas[draft.questionId], draft.visualization);
      if (error) return setFormError(`卡片「${draft.title}」：${error}`);
      for (const { key, label, numeric } of CONTEXT_KEYS) {
        const value = (draft.context[key] ?? '').trim();
        if (numeric && value !== '' && !NUMERIC_PATTERN.test(value))
          return setFormError(`卡片「${draft.title}」的${label}需要是数字。`);
      }
    }
    const form: DashboardForm = {
      name: name.trim(),
      description: description.trim(),
      gameId,
      visibility,
      teamId: visibility === 'TEAM' ? teamId : null,
      version: baseVersion,
      cards: drafts.map(
        (draft): CardForm => ({
          title: draft.title.trim(),
          questionId: draft.questionId,
          params: buildParams(draft, metas[draft.questionId]),
          visualization: draft.visualization,
        }),
      ),
    };
    setSubmitting(true);
    try {
      const saved = await saveDashboard(form, boardId);
      onSaved(saved, !!editor.current);
    } catch (error) {
      if (editing && (error as ApiError | null)?.status === 409) setVersionConflict(true);
      setFormError(error instanceof Error ? error.message : '保存失败');
    } finally {
      setSubmitting(false);
    }
  };

  const destroy = async () => {
    if (boardId === undefined || mutationBlocked) return;
    setSubmitting(true);
    setFormError('');
    try {
      await deleteDashboard(boardId, baseVersion);
      onDeleted(!!editor.current);
    } catch (error) {
      if ((error as ApiError | null)?.status === 409) setVersionConflict(true);
      setFormError(error instanceof Error ? error.message : '删除失败');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <article ref={editor} className="dp-workspace dq-board-editor" aria-label={editing ? '编辑看板' : '新建看板'}>
      <div className="dp-section-head">
        <div>
          <h2>{editing ? '编辑看板' : '新建看板'}</h2>
          <p>保存会整体替换卡片列表；看板绑定当前游戏，卡片逐张按访问者授权。</p>
        </div>
        <div className="dp-actions">
          <button aria-label="保存看板" disabled={mutationBlocked} onClick={save}>
            <Save size={16} />
            保存
          </button>
          <button aria-label="取消编辑看板" onClick={onCancel}>
            <X size={16} />
            取消
          </button>
        </div>
      </div>
      <StatusMessage busy={editing && detail.busy} error={detail.error} retry={detail.refresh} />
      <StatusMessage error={formError} />
      {versionConflict && (
        <div className="dp-actions">
          <button type="button" disabled={busy} onClick={detail.refresh}>
            放弃草稿并加载最新版本
          </button>
        </div>
      )}
      <fieldset className="dq-edit-lock" disabled={baseVersion === null || busy}>
        <div className="dq-board-form">
          <InputField label="看板名称">
            <input
              aria-label="看板名称"
              maxLength={160}
              value={name}
              onChange={(event) => setName(event.target.value)}
            />
          </InputField>
          <InputField label="看板描述">
            <input
              aria-label="看板描述"
              maxLength={500}
              value={description}
              onChange={(event) => setDescription(event.target.value)}
            />
          </InputField>
          <InputField label="共享范围" hint="项目共享即发布；团队共享需要选择团队。">
            <select
              aria-label="看板共享范围"
              value={visibility}
              onChange={(event) => setVisibility(event.target.value as Visibility)}
            >
              <option value="PRIVATE">个人</option>
              <option value="TEAM">团队</option>
              <option value="PROJECT">项目共享</option>
            </select>
          </InputField>
          {visibility === 'TEAM' && (
            <InputField label="团队">
              <select
                aria-label="看板团队"
                value={teamId ?? ''}
                onChange={(event) => setTeamId(event.target.value ? Number(event.target.value) : null)}
              >
                <option value="">选择团队</option>
                {(teams.value ?? []).map((team: TeamOption) => (
                  <option key={team.id} value={team.id}>
                    {team.name}
                  </option>
                ))}
              </select>
            </InputField>
          )}
        </div>
        <CardPicker gameId={gameId} onAdd={addCard} />
        <ol className="dq-card-list" aria-label="看板卡片列表">
          {drafts.map((draft, index) => (
            <CardDraftRow
              key={draft.key}
              draft={draft}
              index={index}
              total={drafts.length}
              meta={metas[draft.questionId]}
              onChange={(changes) => patch(draft.key, changes)}
              onMove={(offset) => move(index, offset)}
              onRemove={() => remove(draft.key)}
            />
          ))}
        </ol>
        {!drafts.length && baseVersion !== null && (
          <EmptyState title="还没有卡片">从上方选择本游戏的保存查询并添加卡片。</EmptyState>
        )}
        {editing && (
          <div className="dp-actions dq-danger-zone">
            {confirmDelete ? (
              <>
                <button aria-label="确认删除看板" disabled={mutationBlocked} onClick={destroy}>
                  <Trash2 size={15} />
                  确认删除看板
                </button>
                <button aria-label="保留看板" onClick={() => setConfirmDelete(false)}>
                  保留看板
                </button>
              </>
            ) : (
              <button aria-label="删除看板" disabled={mutationBlocked} onClick={() => setConfirmDelete(true)}>
                <Trash2 size={15} />
                删除看板
              </button>
            )}
          </div>
        )}
      </fieldset>
    </article>
  );

  function addCard(question: Question) {
    const visualization = question.visualization ?? question.sharedVisualization?.config ?? emptyVisualization();
    setDrafts((current) => [
      ...current,
      { key: nextKey++, questionId: question.id, title: question.name, filters: {}, context: {}, visualization },
    ]);
    void loadMeta(question.id);
  }
}

/** Title, parameter overrides and card view; fields stay disabled until the question definition loads. */
function CardDraftRow({
  draft,
  index,
  total,
  meta,
  onChange,
  onMove,
  onRemove,
}: {
  draft: CardDraft;
  index: number;
  total: number;
  meta: QuestionMeta | undefined;
  onChange: (changes: Partial<CardDraft>) => void;
  onMove: (offset: -1 | 1) => void;
  onRemove: () => void;
}) {
  // Blocked drafts show a removable placeholder: the server withholds their metadata and would
  // refuse to save them, so no editing surface is offered at all.
  if (draft.blocked)
    return (
      <li className="dq-card-row" aria-label={CARD_STATE_LABELS[draft.blocked]}>
        <div className="dq-card-row-head">
          <b>{CARD_STATE_LABELS[draft.blocked]}</b>
          <p className="dp-help">
            {draft.blocked === 'FORBIDDEN'
              ? '你没有这张卡片所引用查询的读取权限；保存前需要先移除这张卡片。'
              : '这张卡片引用的查询已删除；保存前需要先移除这张卡片。'}
          </p>
          <div className="dp-actions">
            <button type="button" aria-label={`移除卡片 ${index + 1}`} onClick={onRemove}>
              <Trash2 size={15} />
            </button>
          </div>
        </div>
      </li>
    );
  const groups = meta?.aggregation?.groups ?? [];
  const metricCount = meta?.aggregation?.metrics.length ?? 0;
  const chartable = metricCount > 0 && groups.length > 0;
  const vizError = visualizationError(meta, draft.visualization);
  return (
    <li className="dq-card-row">
      <div className="dq-card-row-head">
        <InputField label="卡片标题">
          <input
            aria-label={`卡片标题 ${index + 1}`}
            maxLength={160}
            value={draft.title}
            onChange={(event) => onChange({ title: event.target.value })}
          />
        </InputField>
        <span className="dp-help">查询 #{draft.questionId}</span>
        <div className="dp-actions">
          <button type="button" aria-label={`上移卡片 ${index + 1}`} disabled={index === 0} onClick={() => onMove(-1)}>
            <ArrowUp size={15} />
          </button>
          <button
            type="button"
            aria-label={`下移卡片 ${index + 1}`}
            disabled={index === total - 1}
            onClick={() => onMove(1)}
          >
            <ArrowDown size={15} />
          </button>
          <button type="button" aria-label={`移除卡片 ${index + 1}`} onClick={onRemove}>
            <Trash2 size={15} />
          </button>
        </div>
      </div>
      {!meta && <p className="dp-help">正在加载查询定义…</p>}
      {meta && (
        <>
          {meta.filters.length > 0 && (
            <fieldset className="dq-card-params">
              <legend>覆盖过滤值（留空使用查询原值）</legend>
              {meta.filters.map((filter) => {
                const input = {
                  'aria-label': `覆盖 ${filter.field}`,
                  value: Object.prototype.hasOwnProperty.call(draft.filters, filter.field)
                    ? draft.filters[filter.field]
                    : '',
                  onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
                    onChange({ filters: { ...draft.filters, [filter.field]: event.target.value } }),
                };
                return (
                  <InputField key={filter.field} label={`${filter.field}（${filter.operator}）`}>
                    {filter.operator === 'IN' ? (
                      <textarea {...input} rows={2} placeholder="每行一个候选值" />
                    ) : (
                      <input {...input} />
                    )}
                  </InputField>
                );
              })}
            </fieldset>
          )}
          <fieldset className="dq-card-params">
            <legend>覆盖数据范围（留空使用查询原范围）</legend>
            {CONTEXT_KEYS.map(({ key, label }) => (
              <InputField key={key} label={label}>
                <input
                  aria-label={`覆盖 ${label}`}
                  value={draft.context[key] ?? ''}
                  onChange={(event) => onChange({ context: { ...draft.context, [key]: event.target.value } })}
                />
              </InputField>
            ))}
          </fieldset>
          <fieldset className="dq-card-params">
            <legend>卡片视图</legend>
            <InputField label="视图">
              <select
                aria-label={`卡片 ${index + 1} 视图`}
                value={draft.visualization.view}
                onChange={(event) =>
                  onChange({
                    visualization: {
                      view: event.target.value as QuestionVisualization['view'],
                      group: chartable ? draft.visualization.group : null,
                      metric: chartable ? draft.visualization.metric : null,
                    },
                  })
                }
              >
                <option value="table">表格</option>
                {chartable && <option value="bar">柱状图</option>}
                {chartable && <option value="line">折线图</option>}
              </select>
            </InputField>
            {draft.visualization.view !== 'table' && (
              <>
                <InputField label="分组轴">
                  <select
                    aria-label={`卡片 ${index + 1} 分组字段`}
                    value={draft.visualization.group ?? ''}
                    onChange={(event) =>
                      onChange({ visualization: { ...draft.visualization, group: event.target.value } })
                    }
                  >
                    {groups.map((group) => (
                      <option key={group} value={group}>
                        {group}
                      </option>
                    ))}
                  </select>
                </InputField>
                <InputField label="数值指标">
                  <select
                    aria-label={`卡片 ${index + 1} 指标字段`}
                    value={draft.visualization.metric ?? ''}
                    onChange={(event) =>
                      onChange({ visualization: { ...draft.visualization, metric: event.target.value } })
                    }
                  >
                    {Array.from({ length: metricCount }, (_, metricIndex) => `__gm_metric_${metricIndex}`).map(
                      (metric) => (
                        <option key={metric} value={metric}>
                          {metric}
                        </option>
                      ),
                    )}
                  </select>
                </InputField>
              </>
            )}
            {vizError && (
              <p className="dp-message dp-error" role="alert">
                <AlertCircle size={15} />
                {vizError}
              </p>
            )}
          </fieldset>
        </>
      )}
    </li>
  );
}

/** Searches this game's saved questions; adding a card prefills its saved visualization preference. */
function CardPicker({ gameId, onAdd }: { gameId: number; onAdd: (question: Question) => void }) {
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);
  const catalog = useRemote(useCallback(() => questionCatalog(gameId, search, page, false), [gameId, search, page]));
  const [picked, setPicked] = useState<number | null>(null);
  const question = catalog.value?.items.find((item) => item.id === picked);
  return (
    <div className="dq-card-picker">
      <form
        className="dq-search"
        onSubmit={(event) => {
          event.preventDefault();
          setPage(0);
        }}
      >
        <input
          aria-label="搜索要添加的查询"
          maxLength={160}
          value={search}
          onChange={(event) => setSearch(event.target.value)}
          placeholder="按查询名称搜索"
        />
        <button type="submit">
          <Search size={15} />
          搜索
        </button>
      </form>
      <StatusMessage busy={catalog.busy} error={catalog.error} retry={catalog.refresh} />
      <div className="dp-actions">
        <select
          aria-label="选择要添加的查询"
          value={picked ?? ''}
          onChange={(event) => setPicked(event.target.value ? Number(event.target.value) : null)}
        >
          <option value="">从查询库选择…</option>
          {(catalog.value?.items ?? []).map((item) => (
            <option key={item.id} value={item.id}>
              {item.name}
            </option>
          ))}
        </select>
        <button type="button" aria-label="添加卡片" disabled={!question} onClick={() => question && onAdd(question)}>
          <Plus size={15} />
          添加卡片
        </button>
      </div>
      <div className="dp-actions">
        <button type="button" disabled={!page || catalog.busy} onClick={() => setPage(page - 1)}>
          上一页
        </button>
        <button type="button" disabled={!catalog.value?.hasMore || catalog.busy} onClick={() => setPage(page + 1)}>
          下一页
        </button>
        <small className="dp-help">查询库第 {page + 1} 页</small>
      </div>
    </div>
  );
}
