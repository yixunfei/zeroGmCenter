import { InputField } from '../components/Primitives';
import type { PaginationMode } from './paginationRegistration';
import type { HttpCursorPaginationForm, HttpOffsetPaginationForm, HttpPaginationForm } from './paginationRegistration';
import {
  validateCursorPaginationForm,
  validateOffsetPaginationForm,
  validatePaginationForm,
} from './paginationRegistration';

/** Re-exported for existing importers; the mode contract itself lives with the form contracts. */
export type { PaginationMode };

type TextFieldSpec<Key extends string> = {
  key: Key;
  label: string;
  hint: string;
  placeholder: string;
  required?: boolean;
};
type BudgetFieldSpec<Key extends string> = { key: Key; label: string; hint: string; min: number; max: number };

const PAGE_TEXT_FIELDS: readonly TextFieldSpec<
  keyof Pick<HttpPaginationForm, 'itemsField' | 'hasNextField' | 'pageEchoField' | 'pageParam' | 'pageSizeParam'>
>[] = [
  {
    key: 'itemsField',
    label: '数据数组字段（必填）',
    hint: '响应中数据数组的位置，如 data.items',
    placeholder: 'data.items',
    required: true,
  },
  {
    key: 'hasNextField',
    label: '结束标记字段（必填）',
    hint: '布尔值位置，如 data.has_next；只有 false 才确认结束，短页不代表结束',
    placeholder: 'data.has_next',
    required: true,
  },
  {
    key: 'pageEchoField',
    label: '页码回显字段（可选）',
    hint: '服务端回显页码的位置，如 data.page；留空表示不校验',
    placeholder: 'data.page',
  },
  {
    key: 'pageParam',
    label: '页码参数名（必填）',
    hint: '请求中的页码参数，从 1 开始',
    placeholder: 'page',
    required: true,
  },
  {
    key: 'pageSizeParam',
    label: '页大小参数名（必填）',
    hint: '请求中的每页数量参数',
    placeholder: 'page_size',
    required: true,
  },
];

const OFFSET_TEXT_FIELDS: readonly TextFieldSpec<
  keyof Pick<HttpOffsetPaginationForm, 'itemsField' | 'hasNextField' | 'offsetEchoField' | 'offsetParam' | 'limitParam'>
>[] = [
  {
    key: 'itemsField',
    label: '数据数组字段（必填）',
    hint: '响应中数据数组的位置，如 data.items',
    placeholder: 'data.items',
    required: true,
  },
  {
    key: 'hasNextField',
    label: '结束标记字段（必填）',
    hint: '布尔值位置，如 data.has_next；只有 false 才确认结束，短页不代表结束',
    placeholder: 'data.has_next',
    required: true,
  },
  {
    key: 'offsetEchoField',
    label: 'offset 回显字段（可选）',
    hint: '服务端回显 offset 的位置，如 data.offset；留空表示不校验',
    placeholder: 'data.offset',
  },
  {
    key: 'offsetParam',
    label: 'offset 参数名（必填）',
    hint: '请求中的窗口起点参数，从 0 开始',
    placeholder: 'offset',
    required: true,
  },
  {
    key: 'limitParam',
    label: 'limit 参数名（必填）',
    hint: '请求中的每窗行数参数，恒等于登记值',
    placeholder: 'limit',
    required: true,
  },
];

const CURSOR_TEXT_FIELDS: readonly TextFieldSpec<
  keyof Pick<
    HttpCursorPaginationForm,
    'itemsField' | 'hasNextField' | 'nextCursorField' | 'cursorParam' | 'pageSizeParam'
  >
>[] = [
  {
    key: 'itemsField',
    label: '数据数组字段（必填）',
    hint: '响应中数据数组的位置，如 data.items',
    placeholder: 'data.items',
    required: true,
  },
  {
    key: 'hasNextField',
    label: '结束标记字段（必填）',
    hint: '布尔值位置，如 data.has_next；只有 false 才确认结束，短页不代表结束',
    placeholder: 'data.has_next',
    required: true,
  },
  {
    key: 'nextCursorField',
    label: '下一页游标字段（必填）',
    hint: '服务端返回下一页游标的位置，如 data.next_cursor；游标按不透明字符串逐页回传',
    placeholder: 'data.next_cursor',
    required: true,
  },
  {
    key: 'cursorParam',
    label: '游标参数名（必填）',
    hint: '请求中的游标参数；首个请求不带游标，之后逐页回传服务端返回的游标',
    placeholder: 'cursor',
    required: true,
  },
  {
    key: 'pageSizeParam',
    label: '页大小参数名（可选）',
    hint: '请求中的每页数量参数，如 limit；留空表示不发送，仅按登记页大小校验响应',
    placeholder: 'limit',
  },
];

const BUDGET_FIELDS: readonly BudgetFieldSpec<
  keyof Pick<HttpPaginationForm, 'pageSize' | 'maxRequests' | 'maxRows' | 'maxBytes' | 'maxDurationMs'>
>[] = [
  { key: 'pageSize', label: '每页行数', hint: '1–1000 行', min: 1, max: 1000 },
  { key: 'maxRequests', label: '总请求数预算', hint: '1–100000 次，含失败重试', min: 1, max: 100000 },
  { key: 'maxRows', label: '总行数预算', hint: '1–10000000 行', min: 1, max: 10000000 },
  { key: 'maxBytes', label: '总字节数预算', hint: '1024–1000000000 字节（1KB–1GB）', min: 1024, max: 1000000000 },
  {
    key: 'maxDurationMs',
    label: '总耗时预算（毫秒）',
    hint: '1000–3600000 毫秒（1 秒–1 小时）',
    min: 1000,
    max: 3600000,
  },
];

const OFFSET_BUDGET_FIELDS: readonly BudgetFieldSpec<
  keyof Pick<HttpOffsetPaginationForm, 'limit' | 'maxRequests' | 'maxRows' | 'maxBytes' | 'maxDurationMs'>
>[] = [
  { key: 'limit', label: '每窗行数', hint: '1–1000 行，固定窗口步长，从 0 起推进', min: 1, max: 1000 },
  { key: 'maxRequests', label: '总请求数预算', hint: '1–100000 次，含失败重试', min: 1, max: 100000 },
  { key: 'maxRows', label: '总行数预算', hint: '1–10000000 行', min: 1, max: 10000000 },
  { key: 'maxBytes', label: '总字节数预算', hint: '1024–1000000000 字节（1KB–1GB）', min: 1024, max: 1000000000 },
  {
    key: 'maxDurationMs',
    label: '总耗时预算（毫秒）',
    hint: '1000–3600000 毫秒（1 秒–1 小时）',
    min: 1000,
    max: 3600000,
  },
];

const CURSOR_BUDGET_FIELDS: readonly BudgetFieldSpec<
  keyof Pick<HttpCursorPaginationForm, 'pageSize' | 'maxRequests' | 'maxRows' | 'maxBytes' | 'maxDurationMs'>
>[] = [
  { key: 'pageSize', label: '每页行数', hint: '1–1000 行，单页返回超限即拒绝', min: 1, max: 1000 },
  { key: 'maxRequests', label: '总请求数预算', hint: '1–100000 次，含失败重试', min: 1, max: 100000 },
  { key: 'maxRows', label: '总行数预算', hint: '1–10000000 行', min: 1, max: 10000000 },
  { key: 'maxBytes', label: '总字节数预算', hint: '1024–1000000000 字节（1KB–1GB）', min: 1024, max: 1000000000 },
  {
    key: 'maxDurationMs',
    label: '总耗时预算（毫秒）',
    hint: '1000–3600000 毫秒（1 秒–1 小时）',
    min: 1000,
    max: 3600000,
  },
];

const MODE_OPTIONS: readonly { value: PaginationMode; title: string; description: string }[] = [
  { value: 'preview', title: '单次响应预览', description: '仅返回当前一次响应的数据；不登记分页协议。' },
  {
    value: 'paged',
    title: '登记页码分页',
    description:
      '按页码参数逐页请求；连续读取仍受平台会话预算约束，协议预算是请求侧上限，不代表平台可一次性兑现的容量。',
  },
  {
    value: 'offset',
    title: '登记 Offset 分页',
    description:
      '从 0 起按固定窗口逐段推进（offset、limit）；短页不改变步长，结束只由布尔标记确认。连续读取仍受平台会话预算约束。',
  },
  {
    value: 'cursor',
    title: '登记游标分页',
    description:
      '按服务端返回的不透明游标逐页请求；游标仅回传到登记参数，重复或不前进的游标会被拒绝，结束只由布尔标记确认。',
  },
];

/**
 * Explicit mode selection: the read mode is an admin choice, never guessed from a response. The
 * native radio group keeps one Tab stop (the checked radio); arrow keys move between modes.
 */
function ModeChoice({
  mode,
  onModeChange,
  disabled,
  wasRegistered,
  registeredMode,
}: {
  mode: PaginationMode;
  onModeChange: (mode: PaginationMode) => void;
  disabled?: boolean;
  wasRegistered?: boolean;
  registeredMode?: PaginationMode;
}) {
  return (
    <div className="dp-mode-choice" role="radiogroup" aria-label="HTTP 读取方式">
      {MODE_OPTIONS.map((option) => (
        <label key={option.value}>
          <input
            type="radio"
            name="pagination-mode"
            value={option.value}
            disabled={disabled}
            checked={mode === option.value}
            onChange={() => onModeChange(option.value)}
          />
          <span>
            <b>{option.title}</b>
            <small>{option.description}</small>
            {option.value === 'preview' && mode === 'preview' && wasRegistered && (
              <small className="dp-inline-warning">
                {registeredMode === 'offset'
                  ? '保存后将移除已有 Offset 分页登记，恢复为单次响应预览。'
                  : registeredMode === 'cursor'
                    ? '保存后将移除已有游标分页登记，恢复为单次响应预览。'
                    : '保存后将移除已有分页登记，恢复为单次响应预览。'}
              </small>
            )}
          </span>
        </label>
      ))}
    </div>
  );
}

/**
 * One protocol's field grid: five contract text fields (paths and parameter names) plus the five
 * numeric budgets. Both protocols render through this component with their own typed field specs,
 * so the page and offset layouts can never drift apart while their forms stay separate types.
 */
function ProtocolFieldGrid<Key extends string>({
  textFields,
  budgetFields,
  values,
  onValue,
}: {
  textFields: readonly TextFieldSpec<Key>[];
  budgetFields: readonly BudgetFieldSpec<Key>[];
  values: Record<Key, string>;
  onValue: (key: Key, value: string) => void;
}) {
  return (
    <div className="dp-form-grid">
      {textFields.map((field) => (
        <InputField key={field.key} label={field.label} hint={field.hint}>
          <input
            required={field.required}
            value={values[field.key]}
            onChange={(event) => onValue(field.key, event.target.value)}
            placeholder={field.placeholder}
          />
        </InputField>
      ))}
      {budgetFields.map((field) => (
        <InputField key={field.key} label={`${field.label}（必填）`} hint={field.hint}>
          <input
            required
            type="number"
            inputMode="numeric"
            min={field.min}
            max={field.max}
            step={1}
            value={values[field.key]}
            onChange={(event) => onValue(field.key, event.target.value)}
          />
        </InputField>
      ))}
    </div>
  );
}

/**
 * Shared editor for the optional pagination registration of an HTTP binding, used by both
 * creation and editing. The mode is an explicit admin choice — never guessed from a response:
 * “单次响应预览” keeps today's behaviour (and removes an existing registration on save),
 * “登记页码分页” follows registered page numbers, “登记 Offset 分页” advances by fixed
 * offset/limit windows from zero, “登记游标分页” follows the server-returned opaque cursor.
 * All protocols are mutually exclusive server-side (C1); the caller always sends every slot
 * explicitly so none is ever cleared implicitly. Client-side validation only blocks obviously
 * invalid submissions; the server contract stays authoritative.
 */
export function PaginationRegistrationEditor({
  mode,
  onModeChange,
  form,
  offsetForm,
  cursorForm,
  onFormChange,
  onOffsetFormChange,
  onCursorFormChange,
  disabled,
  wasRegistered,
  registeredMode,
}: {
  mode: PaginationMode;
  onModeChange: (mode: PaginationMode) => void;
  form: HttpPaginationForm;
  offsetForm: HttpOffsetPaginationForm;
  cursorForm: HttpCursorPaginationForm;
  onFormChange: (form: HttpPaginationForm) => void;
  onOffsetFormChange: (form: HttpOffsetPaginationForm) => void;
  onCursorFormChange: (form: HttpCursorPaginationForm) => void;
  disabled?: boolean;
  /** True when the binding currently carries a registration, for accurate removal hints. */
  wasRegistered?: boolean;
  /** The protocol the binding currently carries; drives the preview-mode removal hint. */
  registeredMode?: PaginationMode;
}) {
  const error =
    mode === 'paged'
      ? validatePaginationForm(form)
      : mode === 'offset'
        ? validateOffsetPaginationForm(offsetForm)
        : mode === 'cursor'
          ? validateCursorPaginationForm(cursorForm)
          : null;
  const set = (key: keyof HttpPaginationForm, value: string) => onFormChange({ ...form, [key]: value });
  const setOffset = (key: keyof HttpOffsetPaginationForm, value: string) =>
    onOffsetFormChange({ ...offsetForm, [key]: value });
  const setCursor = (key: keyof HttpCursorPaginationForm, value: string) =>
    onCursorFormChange({ ...cursorForm, [key]: value });
  return (
    <fieldset className="dp-pagination-editor" disabled={disabled}>
      <legend>HTTP 读取方式</legend>
      <p className="dp-help">
        预览只展示当前一次响应；登记分页后，连续读取会按登记参数逐页请求，直到结束标记确认末页。读取方式由你显式选择，不会从响应内容猜测协议；同一绑定只能登记一种分页协议。
      </p>
      <ModeChoice
        mode={mode}
        onModeChange={onModeChange}
        disabled={disabled}
        wasRegistered={wasRegistered}
        registeredMode={registeredMode}
      />
      {mode === 'paged' && (
        <>
          <ProtocolFieldGrid textFields={PAGE_TEXT_FIELDS} budgetFields={BUDGET_FIELDS} values={form} onValue={set} />
          {error && (
            <p className="dp-inline-error" role="alert">
              {error}
            </p>
          )}
        </>
      )}
      {mode === 'offset' && (
        <>
          <ProtocolFieldGrid
            textFields={OFFSET_TEXT_FIELDS}
            budgetFields={OFFSET_BUDGET_FIELDS}
            values={offsetForm}
            onValue={setOffset}
          />
          {error && (
            <p className="dp-inline-error" role="alert">
              {error}
            </p>
          )}
        </>
      )}
      {mode === 'cursor' && (
        <>
          <ProtocolFieldGrid
            textFields={CURSOR_TEXT_FIELDS}
            budgetFields={CURSOR_BUDGET_FIELDS}
            values={cursorForm}
            onValue={setCursor}
          />
          {error && (
            <p className="dp-inline-error" role="alert">
              {error}
            </p>
          )}
        </>
      )}
    </fieldset>
  );
}
