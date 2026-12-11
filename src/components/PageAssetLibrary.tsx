import { useCallback, useEffect, useMemo, useState } from 'react';
import { BookOpen, Copy, Download, Save, X } from 'lucide-react';
import {
  getPageAsset,
  listPageAssets,
  listPageAssetVersions,
  savePageAsset,
  type PageAsset,
  type PageAssetKind,
} from '../pageAssetApi';
import {
  parsePageSchema,
  serializePageSchema,
  type PageAssetInput,
  type PageComponent,
  type PageSchema,
} from '../pageSchema';
import { componentEntries } from '../pageTree';
import { useRemote } from '../dataPlatform/useRemote';
import { StatusMessage } from '../dataPlatform/components/Primitives';
import { PageAssetImpactPanel } from './PageAssetImpactPanel';
import { PageAssetInputsEditor, PageAssetInputValues } from './PageAssetInputsEditor';
import {
  materializePageAssetInputs,
  pageAssetInputKey,
  pageAssetInputOptions,
  resolvePageAssetInputs,
  type PageAssetInputValue,
} from '../pageAssetInputs';

const labels: Record<PageAssetKind, string> = { PAGE: '页面模板', FRAGMENT: '页面片段', COMPONENT: '业务组件' };
export type PageAssetApplication = {
  asset: PageAsset;
  revision: number;
  content: PageSchema;
  copy: boolean;
  target?: string;
};

export function PageAssetLibrary({
  schema,
  selected,
  onApply,
  onClose,
}: {
  schema: PageSchema;
  selected?: PageComponent;
  onApply: (operation: PageAssetApplication) => void;
  onClose: () => void;
}) {
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);
  const [asset, setAsset] = useState<PageAsset>();
  const [revision, setRevision] = useState<number>();
  const [copy, setCopy] = useState(false);
  const [target, setTarget] = useState<string>();
  const [showImpact, setShowImpact] = useState(false);
  const [inputs, setInputs] = useState<PageAssetInput[]>([]);
  const [inputValues, setInputValues] = useState<Record<string, PageAssetInputValue>>({});
  const [savedAs, setSavedAs] = useState<PageAsset>();
  const [kind, setKind] = useState<PageAssetKind>('PAGE');
  const [name, setName] = useState('');
  const [tags, setTags] = useState('');
  const [coverColor, setCoverColor] = useState('#5274f6');
  const [team, setTeam] = useState<number>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const catalog = useRemote(useCallback(() => listPageAssets(search, page), [search, page]));
  const history = useRemote(
    useCallback(
      async () => (asset ? { id: asset.id, versions: await listPageAssetVersions(asset.id) } : undefined),
      [asset],
    ),
  );
  const visibleVersions = history.value?.id === asset?.id ? history.value?.versions : undefined;
  const [content, setContent] = useState<{
    id: number;
    version: number;
    schema: PageSchema;
    inputs: ReturnType<typeof resolvePageAssetInputs>;
  }>();
  useEffect(() => {
    if (!asset || revision === undefined) return;
    const controller = new AbortController();
    getPageAsset(asset.id, revision, controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        const schema = parsePageSchema(result.configJson);
        setContent({ id: asset.id, version: revision, schema, inputs: resolvePageAssetInputs(schema) });
      })
      .catch((failure: Error) => {
        if (!controller.signal.aborted) setError(failure.message);
      });
    return () => controller.abort();
  }, [asset, revision]);
  const selectedContent = content?.id === asset?.id && content?.version === revision ? content : undefined;
  const assetSchema =
    kind === 'PAGE'
      ? { ...schema, sourceAsset: undefined }
      : {
          ...schema,
          description: name.trim(),
          sourceAsset: undefined,
          components: selected ? [{ ...selected, sourceAsset: undefined }] : [],
        };
  const inputOptions = pageAssetInputOptions(assetSchema);
  const activeInputs = inputs.filter((input) =>
    inputOptions.some((option) => pageAssetInputKey(option) === pageAssetInputKey(input)),
  );
  const references = useMemo(
    () =>
      asset
        ? componentEntries(schema.components).filter(({ component }) => component.sourceAsset?.id === asset.id)
        : [],
    [schema, asset],
  );
  const targetReference = target
    ? references.find(({ component }) => component.id === target)?.component.sourceAsset
    : asset?.kind === 'PAGE' && schema.sourceAsset?.id === asset.id
      ? schema.sourceAsset
      : undefined;

  function select(item: PageAsset) {
    setAsset(item);
    setRevision(item.revision);
    setTarget(undefined);
    setCopy(false);
    setShowImpact(false);
    setInputValues({});
    setError('');
  }

  function update(item: PageAsset) {
    setSavedAs(item);
    setKind(item.kind);
    setName(item.name);
    setTags(item.tags);
    setCoverColor(item.coverColor || '#5274f6');
    setTeam(item.teamId ?? undefined);
    setInputs([]);
  }

  function apply() {
    if (!asset || !selectedContent || revision === undefined) return;
    try {
      const content = materializePageAssetInputs(selectedContent.schema, inputValues);
      onApply({ asset, revision, content, copy, target });
    } catch (failure) {
      setError((failure as Error).message);
    }
  }

  async function save() {
    if (busy || !name.trim() || (kind !== 'PAGE' && !selected) || activeInputs.some(({ label }) => !label.trim()))
      return;
    setBusy(true);
    setError('');
    try {
      const config = { ...assetSchema, assetInputs: activeInputs.length ? activeInputs : undefined };
      const result = await savePageAsset(
        {
          kind,
          name,
          tags,
          coverColor,
          teamId: team ?? null,
          revision: savedAs?.revision,
          configJson: serializePageSchema(config),
        },
        savedAs?.id,
      );
      select(result);
      setSavedAs(undefined);
      setName('');
      setTags('');
      setCoverColor('#5274f6');
      setTeam(undefined);
      setInputs([]);
      catalog.refresh();
    } catch (failure) {
      setError((failure as Error).message || '模板保存失败');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel table-panel" aria-label="页面模板库">
      <div className="panel-head">
        <h3>
          <BookOpen size={16} /> 页面模板库
        </h3>
        <button type="button" className="icon-btn" aria-label="关闭模板库" onClick={onClose}>
          <X size={16} />
        </button>
      </div>
      {error && <p role="alert">{error}</p>}
      <div className="config-form">
        <div className="toolbar">
          <label>
            搜索模板
            <input
              type="search"
              value={search}
              maxLength={150}
              onChange={(event) => {
                setPage(0);
                setSearch(event.target.value);
              }}
            />
          </label>
          <button
            type="button"
            className="outline"
            disabled={catalog.busy || page === 0}
            onClick={() => setPage(page - 1)}
          >
            上一页
          </button>
          <button
            type="button"
            className="outline"
            disabled={catalog.busy || !catalog.value?.hasMore}
            onClick={() => setPage(page + 1)}
          >
            下一页
          </button>
        </div>
        <StatusMessage busy={catalog.busy} error={catalog.error} retry={catalog.refresh} />
        {(catalog.value?.items ?? []).map((item) => (
          <div className="toolbar" key={item.id}>
            <button type="button" className="outline" aria-pressed={asset?.id === item.id} onClick={() => select(item)}>
              {item.coverColor && (
                <span className="page-asset-swatch" aria-hidden="true" style={{ backgroundColor: item.coverColor }} />
              )}
              {item.name} · {labels[item.kind]} · 版本 {item.revision}
            </button>
            {item.tags && <span>{item.tags}</span>}
            {item.editable && (
              <button type="button" className="outline" onClick={() => update(item)}>
                保存新版本
              </button>
            )}
          </div>
        ))}
        {asset && (
          <div className="nested-editor">
            <h4>{asset.name}</h4>
            <label>
              模板版本
              <select
                aria-label="模板版本"
                value={revision}
                onChange={(event) => {
                  setRevision(Number(event.target.value));
                  setInputValues({});
                  setError('');
                }}
              >
                {(visibleVersions ?? [{ revision: asset.revision }]).map(({ revision: value }) => (
                  <option key={value} value={value}>
                    {value}
                  </option>
                ))}
              </select>
            </label>
            <StatusMessage busy={history.busy} error={history.error} retry={history.refresh} />
            {references.length > 0 && asset.kind !== 'PAGE' && (
              <label>
                应用位置
                <select
                  aria-label="应用位置"
                  value={target ?? ''}
                  onChange={(event) => setTarget(event.target.value || undefined)}
                >
                  <option value="">插入新组件</option>
                  {references.map(({ component }) => (
                    <option key={component.id} value={component.id}>
                      替换 {component.title || component.id}
                    </option>
                  ))}
                </select>
              </label>
            )}
            <p>
              {asset.kind === 'PAGE'
                ? '将模板应用到当前页面草稿。'
                : target
                  ? '将所选版本应用到已有组件。'
                  : '将所选版本插入当前页面草稿。'}
            </p>
            {targetReference && (
              <p>
                当前草稿引用版本 {targetReference.revision}，应用后引用版本 {revision}。
              </p>
            )}
            <button
              type="button"
              className="outline"
              aria-expanded={showImpact}
              onClick={() => setShowImpact((open) => !open)}
            >
              {showImpact ? '收起影响范围' : '查看影响范围'}
            </button>
            {showImpact && <PageAssetImpactPanel key={asset.id} assetId={asset.id} />}
            {selectedContent && (
              <PageAssetInputValues inputs={selectedContent.inputs} values={inputValues} onChange={setInputValues} />
            )}
            <div className="toolbar">
              <button type="button" className="outline" aria-pressed={!copy} onClick={() => setCopy(false)}>
                <Download size={14} /> 引用版本
              </button>
              <button type="button" className="outline" aria-pressed={copy} onClick={() => setCopy(true)}>
                <Copy size={14} /> 复制内容
              </button>
              <button
                type="button"
                className="primary"
                disabled={!selectedContent || revision === undefined}
                onClick={apply}
              >
                应用模板版本
              </button>
            </div>
          </div>
        )}
        <div className="nested-editor">
          <h4>{savedAs ? `更新 ${savedAs.name}` : '保存到模板库'}</h4>
          <div className="inline-fields">
            <label>
              模板类型
              <select
                aria-label="模板类型"
                value={kind}
                disabled={!!savedAs || busy}
                onChange={(event) => setKind(event.target.value as PageAssetKind)}
              >
                {Object.entries(labels).map(([value, label]) => (
                  <option key={value} value={value}>
                    {label}
                  </option>
                ))}
              </select>
            </label>
            <label>
              模板名称
              <input value={name} maxLength={150} onChange={(event) => setName(event.target.value)} />
            </label>
            <label>
              标签
              <input value={tags} maxLength={500} onChange={(event) => setTags(event.target.value)} />
            </label>
            <label>
              封面颜色
              <input type="color" value={coverColor} onChange={(event) => setCoverColor(event.target.value)} />
            </label>
            <label>
              共享范围
              <select
                aria-label="共享范围"
                value={team ?? ''}
                onChange={(event) => setTeam(event.target.value ? Number(event.target.value) : undefined)}
              >
                <option value="">仅自己</option>
                {(catalog.value?.teams ?? []).map((item) => (
                  <option key={item.id} value={item.id}>
                    {item.name}
                  </option>
                ))}
              </select>
            </label>
          </div>
          <PageAssetInputsEditor options={inputOptions} inputs={activeInputs} onChange={setInputs} />
          <button
            type="button"
            className="outline"
            disabled={
              busy || !name.trim() || (kind !== 'PAGE' && !selected) || activeInputs.some(({ label }) => !label.trim())
            }
            onClick={() => void save()}
          >
            <Save size={14} /> {savedAs ? '提交模板新版本' : '保存模板'}
          </button>
          {savedAs && (
            <button type="button" className="outline" disabled={busy} onClick={() => setSavedAs(undefined)}>
              取消更新
            </button>
          )}
        </div>
      </div>
    </section>
  );
}
