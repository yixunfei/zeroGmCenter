import type { HttpCursorPagination, HttpOffsetPagination, HttpPagination } from '../types';

/**
 * The explicitly selected HTTP read mode; kept beside the form contracts so the slot conversion
 * below stays next to the forms it converts. “单次响应预览” registers no protocol.
 */
export type PaginationMode = 'preview' | 'paged' | 'offset' | 'cursor';

/**
 * All three registration slots of one save payload. Exactly one slot is ever non-null (the
 * server rejects more), and every slot is always carried explicitly so switching modes never
 * relies on an omitted field to clear another registration.
 */
export type PaginationSlots = {
  httpPagination: HttpPagination | null;
  httpOffsetPagination: HttpOffsetPagination | null;
  httpCursorPagination: HttpCursorPagination | null;
};

/**
 * Client-side contract for the registered page/pageSize pagination protocol. Mirrors
 * DataContract.HttpPagination on the server (validation ranges, dot-path and token shapes);
 * the server stays authoritative — these checks only stop obviously invalid submissions.
 */
export type HttpPaginationForm = {
  itemsField: string;
  hasNextField: string;
  pageEchoField: string;
  pageParam: string;
  pageSizeParam: string;
  pageSize: string;
  maxRequests: string;
  maxRows: string;
  maxBytes: string;
  maxDurationMs: string;
};

/**
 * Client-side contract for the registered offset/limit pagination protocol (slice B). Mirrors
 * DataContract.HttpOffsetPagination only — the page form fields must never be reused as offset
 * fields and vice versa, so the two form types stay structurally separate.
 */
export type HttpOffsetPaginationForm = {
  itemsField: string;
  hasNextField: string;
  offsetEchoField: string;
  offsetParam: string;
  limitParam: string;
  limit: string;
  maxRequests: string;
  maxRows: string;
  maxBytes: string;
  maxDurationMs: string;
};

/**
 * Client-side contract for the registered cursor pagination protocol (H03-HTTP-CURSOR R1).
 * Mirrors DataContract.HttpCursorPagination only — the opaque token is a server-returned string,
 * so this form has no echo field; the optional page-size parameter may stay blank (never sent).
 */
export type HttpCursorPaginationForm = {
  itemsField: string;
  hasNextField: string;
  nextCursorField: string;
  cursorParam: string;
  pageSizeParam: string;
  pageSize: string;
  maxRequests: string;
  maxRows: string;
  maxBytes: string;
  maxDurationMs: string;
};

/** Explicit, editable defaults; the admin still confirms every field before saving. */
export const defaultPaginationForm = (): HttpPaginationForm => ({
  itemsField: '',
  hasNextField: '',
  pageEchoField: '',
  pageParam: 'page',
  pageSizeParam: 'page_size',
  pageSize: '100',
  maxRequests: '1000',
  maxRows: '100000',
  maxBytes: '100000000',
  maxDurationMs: '600000',
});

/** Offset-mode defaults; budgets share the page domains, only the window fields differ. */
export const defaultOffsetPaginationForm = (): HttpOffsetPaginationForm => ({
  itemsField: '',
  hasNextField: '',
  offsetEchoField: '',
  offsetParam: 'offset',
  limitParam: 'limit',
  limit: '100',
  maxRequests: '1000',
  maxRows: '100000',
  maxBytes: '100000000',
  maxDurationMs: '600000',
});

/** Cursor-mode defaults; the optional page-size parameter stays blank (never sent). */
export const defaultCursorPaginationForm = (): HttpCursorPaginationForm => ({
  itemsField: '',
  hasNextField: '',
  nextCursorField: '',
  cursorParam: 'cursor',
  pageSizeParam: '',
  pageSize: '100',
  maxRequests: '1000',
  maxRows: '100000',
  maxBytes: '100000000',
  maxDurationMs: '600000',
});

const DOT_PATH = /^[A-Za-z0-9_-]{1,64}(\.[A-Za-z0-9_-]{1,64})*$/;
const TOKEN = /^[A-Za-z0-9_-]{1,64}$/;
/**
 * Server-side total length limit for the two required dot paths and the optional page echo
 * (DataContract.HttpPagination constructor + @Size(max=128) on every field path). Segment length
 * alone is not enough: 64+1+64 characters passes every segment check but is rejected by the
 * server, so it must never leave the client.
 */
const REQUIRED_PATH_MAX_LENGTH = 128;

type NumericBudget = { label: string; min: number; max: number };
const BUDGETS: Record<
  keyof Pick<HttpPaginationForm, 'pageSize' | 'maxRequests' | 'maxRows' | 'maxBytes' | 'maxDurationMs'>,
  NumericBudget
> = {
  pageSize: { label: '每页数量', min: 1, max: 1000 },
  maxRequests: { label: '总请求数预算', min: 1, max: 100000 },
  maxRows: { label: '总行数预算', min: 1, max: 10000000 },
  maxBytes: { label: '总字节数预算', min: 1024, max: 1000000000 },
  maxDurationMs: { label: '总耗时预算', min: 1000, max: 3600000 },
};

/** The offset window size shares the page pageSize domain (1–1000); only its label differs. */
const OFFSET_BUDGETS: Record<
  keyof Pick<HttpOffsetPaginationForm, 'limit' | 'maxRequests' | 'maxRows' | 'maxBytes' | 'maxDurationMs'>,
  NumericBudget
> = {
  limit: { label: '每窗口行数', min: 1, max: 1000 },
  maxRequests: { label: '总请求数预算', min: 1, max: 100000 },
  maxRows: { label: '总行数预算', min: 1, max: 10000000 },
  maxBytes: { label: '总字节数预算', min: 1024, max: 1000000000 },
  maxDurationMs: { label: '总耗时预算', min: 1000, max: 3600000 },
};

/** The cursor page size shares the page pageSize domain (1–1000); only its label differs. */
const CURSOR_BUDGETS: Record<
  keyof Pick<HttpCursorPaginationForm, 'pageSize' | 'maxRequests' | 'maxRows' | 'maxBytes' | 'maxDurationMs'>,
  NumericBudget
> = {
  pageSize: { label: '每页行数', min: 1, max: 1000 },
  maxRequests: { label: '总请求数预算', min: 1, max: 100000 },
  maxRows: { label: '总行数预算', min: 1, max: 10000000 },
  maxBytes: { label: '总字节数预算', min: 1024, max: 1000000000 },
  maxDurationMs: { label: '总耗时预算', min: 1000, max: 3600000 },
};

function budgetError(key: keyof typeof BUDGETS, raw: string): string | null {
  if (!raw.trim()) return `${BUDGETS[key].label}不能为空`;
  const value = Number(raw);
  if (!Number.isSafeInteger(value)) return `${BUDGETS[key].label}必须是整数`;
  if (value < BUDGETS[key].min || value > BUDGETS[key].max)
    return `${BUDGETS[key].label}应在 ${BUDGETS[key].min.toLocaleString()}–${BUDGETS[key].max.toLocaleString()} 之间`;
  return null;
}

function offsetBudgetError(key: keyof typeof OFFSET_BUDGETS, raw: string): string | null {
  if (!raw.trim()) return `${OFFSET_BUDGETS[key].label}不能为空`;
  const value = Number(raw);
  if (!Number.isSafeInteger(value)) return `${OFFSET_BUDGETS[key].label}必须是整数`;
  if (value < OFFSET_BUDGETS[key].min || value > OFFSET_BUDGETS[key].max)
    return `${OFFSET_BUDGETS[key].label}应在 ${OFFSET_BUDGETS[key].min.toLocaleString()}–${OFFSET_BUDGETS[key].max.toLocaleString()} 之间`;
  return null;
}

function cursorBudgetError(key: keyof typeof CURSOR_BUDGETS, raw: string): string | null {
  if (!raw.trim()) return `${CURSOR_BUDGETS[key].label}不能为空`;
  const value = Number(raw);
  if (!Number.isSafeInteger(value)) return `${CURSOR_BUDGETS[key].label}必须是整数`;
  if (value < CURSOR_BUDGETS[key].min || value > CURSOR_BUDGETS[key].max)
    return `${CURSOR_BUDGETS[key].label}应在 ${CURSOR_BUDGETS[key].min.toLocaleString()}–${CURSOR_BUDGETS[key].max.toLocaleString()} 之间`;
  return null;
}

/** Returns the first validation problem, or null when the form can be submitted. */
export function validatePaginationForm(form: HttpPaginationForm): string | null {
  if (!form.itemsField.trim()) return '分页数据字段不能为空';
  if (!DOT_PATH.test(form.itemsField)) return '分页数据字段必须是点路径，如 data.items';
  if (form.itemsField.length > REQUIRED_PATH_MAX_LENGTH) return '分页数据字段总长度不能超过 128 字符，请缩短路径';
  if (!form.hasNextField.trim()) return '分页结束标记字段不能为空';
  if (!DOT_PATH.test(form.hasNextField)) return '分页结束标记字段必须是点路径，如 data.has_next';
  if (form.hasNextField.length > REQUIRED_PATH_MAX_LENGTH) return '分页结束标记字段总长度不能超过 128 字符，请缩短路径';
  if (form.pageEchoField.trim() && !DOT_PATH.test(form.pageEchoField.trim()))
    return '页码回显字段必须是点路径，或留空表示不校验';
  if (form.pageEchoField.trim().length > REQUIRED_PATH_MAX_LENGTH)
    return '页码回显字段总长度不能超过 128 字符，请缩短路径';
  if (!TOKEN.test(form.pageParam)) return '页码参数名只能包含字母、数字、下划线或连字符（1–64 字符）';
  if (!TOKEN.test(form.pageSizeParam)) return '页大小参数名只能包含字母、数字、下划线或连字符（1–64 字符）';
  for (const key of Object.keys(BUDGETS) as (keyof typeof BUDGETS)[]) {
    const error = budgetError(key, form[key]);
    if (error) return error;
  }
  return null;
}

/**
 * Converts a validated form into the API payload. An empty page echo becomes null (no echo
 * validation); returns null while any field is invalid so an invalid protocol is never sent.
 */
export function formToProtocol(form: HttpPaginationForm): HttpPagination | null {
  if (validatePaginationForm(form)) return null;
  return {
    itemsField: form.itemsField.trim(),
    hasNextField: form.hasNextField.trim(),
    pageEchoField: form.pageEchoField.trim() || null,
    pageParam: form.pageParam,
    pageSizeParam: form.pageSizeParam,
    pageSize: Number(form.pageSize),
    maxRequests: Number(form.maxRequests),
    maxRows: Number(form.maxRows),
    maxBytes: Number(form.maxBytes),
    maxDurationMs: Number(form.maxDurationMs),
  };
}

/** Echoes an existing registration back into the editable form. */
export function protocolToForm(protocol: HttpPagination | null | undefined): HttpPaginationForm {
  return {
    ...defaultPaginationForm(),
    ...(protocol
      ? {
          itemsField: protocol.itemsField,
          hasNextField: protocol.hasNextField,
          pageEchoField: protocol.pageEchoField || '',
          pageParam: protocol.pageParam,
          pageSizeParam: protocol.pageSizeParam,
          pageSize: String(protocol.pageSize),
          maxRequests: String(protocol.maxRequests),
          maxRows: String(protocol.maxRows),
          maxBytes: String(protocol.maxBytes),
          maxDurationMs: String(protocol.maxDurationMs),
        }
      : {}),
  };
}

/**
 * Mirror of the server-side HttpOffsetPagination compact constructor (DataContract.java):
 * same dot paths, same total-length caps, same token parameters, same budget domains. Only the
 * window fields differ from the page form — a page field must never be validated as offset.
 */
export function validateOffsetPaginationForm(form: HttpOffsetPaginationForm): string | null {
  if (!form.itemsField.trim()) return '分页数据字段不能为空';
  if (!DOT_PATH.test(form.itemsField)) return '分页数据字段必须是点路径，如 data.items';
  if (form.itemsField.length > REQUIRED_PATH_MAX_LENGTH) return '分页数据字段总长度不能超过 128 字符，请缩短路径';
  if (!form.hasNextField.trim()) return '分页结束标记字段不能为空';
  if (!DOT_PATH.test(form.hasNextField)) return '分页结束标记字段必须是点路径，如 data.has_next';
  if (form.hasNextField.length > REQUIRED_PATH_MAX_LENGTH) return '分页结束标记字段总长度不能超过 128 字符，请缩短路径';
  if (form.offsetEchoField.trim() && !DOT_PATH.test(form.offsetEchoField.trim()))
    return 'offset 回显字段必须是点路径，或留空表示不校验';
  if (form.offsetEchoField.trim().length > REQUIRED_PATH_MAX_LENGTH)
    return 'offset 回显字段总长度不能超过 128 字符，请缩短路径';
  if (!TOKEN.test(form.offsetParam)) return 'offset 参数名只能包含字母、数字、下划线或连字符（1–64 字符）';
  if (!TOKEN.test(form.limitParam)) return 'limit 参数名只能包含字母、数字、下划线或连字符（1–64 字符）';
  for (const key of Object.keys(OFFSET_BUDGETS) as (keyof typeof OFFSET_BUDGETS)[]) {
    const error = offsetBudgetError(key, form[key]);
    if (error) return error;
  }
  return null;
}

/**
 * Converts a validated offset form into the API payload. A blank offset echo becomes null
 * (no echo validation); returns null while any field is invalid so nothing is ever sent.
 */
export function offsetFormToProtocol(form: HttpOffsetPaginationForm): HttpOffsetPagination | null {
  if (validateOffsetPaginationForm(form)) return null;
  return {
    itemsField: form.itemsField.trim(),
    hasNextField: form.hasNextField.trim(),
    offsetEchoField: form.offsetEchoField.trim() || null,
    offsetParam: form.offsetParam,
    limitParam: form.limitParam,
    limit: Number(form.limit),
    maxRequests: Number(form.maxRequests),
    maxRows: Number(form.maxRows),
    maxBytes: Number(form.maxBytes),
    maxDurationMs: Number(form.maxDurationMs),
  };
}

/** Echoes an existing offset registration back into the editable form. */
export function offsetProtocolToForm(protocol: HttpOffsetPagination | null | undefined): HttpOffsetPaginationForm {
  return {
    ...defaultOffsetPaginationForm(),
    ...(protocol
      ? {
          itemsField: protocol.itemsField,
          hasNextField: protocol.hasNextField,
          offsetEchoField: protocol.offsetEchoField || '',
          offsetParam: protocol.offsetParam,
          limitParam: protocol.limitParam,
          limit: String(protocol.limit),
          maxRequests: String(protocol.maxRequests),
          maxRows: String(protocol.maxRows),
          maxBytes: String(protocol.maxBytes),
          maxDurationMs: String(protocol.maxDurationMs),
        }
      : {}),
  };
}

/**
 * Mirror of the server-side HttpCursorPagination compact constructor (DataContract.java): same
 * dot paths, same total-length caps, same token parameters, same budget domains. The cursor form
 * has no echo field — the token is opaque and structurally validated server-side on every page.
 */
export function validateCursorPaginationForm(form: HttpCursorPaginationForm): string | null {
  if (!form.itemsField.trim()) return '分页数据字段不能为空';
  if (!DOT_PATH.test(form.itemsField)) return '分页数据字段必须是点路径，如 data.items';
  if (form.itemsField.length > REQUIRED_PATH_MAX_LENGTH) return '分页数据字段总长度不能超过 128 字符，请缩短路径';
  if (!form.hasNextField.trim()) return '分页结束标记字段不能为空';
  if (!DOT_PATH.test(form.hasNextField)) return '分页结束标记字段必须是点路径，如 data.has_next';
  if (form.hasNextField.length > REQUIRED_PATH_MAX_LENGTH) return '分页结束标记字段总长度不能超过 128 字符，请缩短路径';
  if (!form.nextCursorField.trim()) return '下一页游标字段不能为空';
  if (!DOT_PATH.test(form.nextCursorField)) return '下一页游标字段必须是点路径，如 data.next_cursor';
  if (form.nextCursorField.length > REQUIRED_PATH_MAX_LENGTH)
    return '下一页游标字段总长度不能超过 128 字符，请缩短路径';
  if (!TOKEN.test(form.cursorParam)) return '游标参数名只能包含字母、数字、下划线或连字符（1–64 字符）';
  if (form.pageSizeParam.trim() && !TOKEN.test(form.pageSizeParam.trim()))
    return '页大小参数名只能包含字母、数字、下划线或连字符，或留空表示不发送';
  for (const key of Object.keys(CURSOR_BUDGETS) as (keyof typeof CURSOR_BUDGETS)[]) {
    const error = cursorBudgetError(key, form[key]);
    if (error) return error;
  }
  return null;
}

/**
 * Converts a validated cursor form into the API payload. A blank page-size parameter becomes
 * null (never sent); returns null while any field is invalid so nothing is ever sent.
 */
export function cursorFormToProtocol(form: HttpCursorPaginationForm): HttpCursorPagination | null {
  if (validateCursorPaginationForm(form)) return null;
  return {
    itemsField: form.itemsField.trim(),
    hasNextField: form.hasNextField.trim(),
    nextCursorField: form.nextCursorField.trim(),
    cursorParam: form.cursorParam,
    pageSizeParam: form.pageSizeParam.trim() || null,
    pageSize: Number(form.pageSize),
    maxRequests: Number(form.maxRequests),
    maxRows: Number(form.maxRows),
    maxBytes: Number(form.maxBytes),
    maxDurationMs: Number(form.maxDurationMs),
  };
}

/** Echoes an existing cursor registration back into the editable form. */
export function cursorProtocolToForm(protocol: HttpCursorPagination | null | undefined): HttpCursorPaginationForm {
  return {
    ...defaultCursorPaginationForm(),
    ...(protocol
      ? {
          itemsField: protocol.itemsField,
          hasNextField: protocol.hasNextField,
          nextCursorField: protocol.nextCursorField,
          cursorParam: protocol.cursorParam,
          pageSizeParam: protocol.pageSizeParam || '',
          pageSize: String(protocol.pageSize),
          maxRequests: String(protocol.maxRequests),
          maxRows: String(protocol.maxRows),
          maxBytes: String(protocol.maxBytes),
          maxDurationMs: String(protocol.maxDurationMs),
        }
      : {}),
  };
}

/**
 * The three payload slots of one selected mode (H03-HTTP-CURSOR R2): the active mode's converted
 * form and explicit null for both other slots; 'invalid' marks an active form that failed
 * validation and must never leave the client. Pure conversion of exactly the forms passed in —
 * callers remain responsible for only offering the modes their source supports.
 */
export function paginationSlotsFor(
  mode: PaginationMode,
  form: HttpPaginationForm,
  offsetForm: HttpOffsetPaginationForm,
  cursorForm: HttpCursorPaginationForm,
): PaginationSlots | 'invalid' {
  if (mode === 'paged') {
    const page = formToProtocol(form);
    if (!page) return 'invalid';
    return { httpPagination: page, httpOffsetPagination: null, httpCursorPagination: null };
  }
  if (mode === 'offset') {
    const offset = offsetFormToProtocol(offsetForm);
    if (!offset) return 'invalid';
    return { httpPagination: null, httpOffsetPagination: offset, httpCursorPagination: null };
  }
  if (mode === 'cursor') {
    const cursor = cursorFormToProtocol(cursorForm);
    if (!cursor) return 'invalid';
    return { httpPagination: null, httpOffsetPagination: null, httpCursorPagination: cursor };
  }
  return { httpPagination: null, httpOffsetPagination: null, httpCursorPagination: null };
}

/**
 * Accurate read-mode summary of a binding's pagination registration: a cursor registration must
 * never be displayed as single-response preview. More than one protocol at once is rejected by
 * the server (C1); it is defensively shown as an anomaly instead of hidden.
 */
export function bindingReadModeSummary(
  page: HttpPagination | null | undefined,
  offset: HttpOffsetPagination | null | undefined,
  cursor: HttpCursorPagination | null | undefined,
): string {
  const registered = [page, offset, cursor].filter(Boolean);
  if (registered.length > 1) return '分页登记异常';
  if (cursor) return `游标分页 · 每页 ${cursor.pageSize} 行`;
  if (offset) return `Offset 分页 · 每窗 ${offset.limit} 行`;
  if (page) return `页码分页 · 每页 ${page.pageSize} 行`;
  return '单次响应预览';
}
