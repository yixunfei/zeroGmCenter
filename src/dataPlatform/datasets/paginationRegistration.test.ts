import { describe, expect, it } from 'vitest';
import {
  bindingReadModeSummary,
  cursorFormToProtocol,
  cursorProtocolToForm,
  defaultCursorPaginationForm,
  defaultOffsetPaginationForm,
  defaultPaginationForm,
  formToProtocol,
  offsetFormToProtocol,
  offsetProtocolToForm,
  paginationSlotsFor,
  validateCursorPaginationForm,
  validateOffsetPaginationForm,
  validatePaginationForm,
} from './paginationRegistration';
import type { HttpCursorPagination, HttpOffsetPagination, HttpPagination } from '../types';

const validForm = () => ({
  ...defaultPaginationForm(),
  itemsField: 'data.items',
  hasNextField: 'data.has_next',
});

const pageProtocol = (pageSize: number): HttpPagination => ({
  itemsField: 'data.items',
  hasNextField: 'data.has_next',
  pageEchoField: null,
  pageParam: 'page',
  pageSizeParam: 'page_size',
  pageSize,
  maxRequests: 1000,
  maxRows: 100000,
  maxBytes: 100000000,
  maxDurationMs: 600000,
});

const offsetProtocol = (limit: number): HttpOffsetPagination => ({
  itemsField: 'data.items',
  hasNextField: 'data.has_next',
  offsetEchoField: null,
  offsetParam: 'offset',
  limitParam: 'limit',
  limit,
  maxRequests: 1000,
  maxRows: 100000,
  maxBytes: 100000000,
  maxDurationMs: 600000,
});

const cursorProtocol = (pageSize: number): HttpCursorPagination => ({
  itemsField: 'data.items',
  hasNextField: 'data.has_next',
  nextCursorField: 'data.next_cursor',
  cursorParam: 'cursor',
  pageSizeParam: null,
  pageSize,
  maxRequests: 1000,
  maxRows: 100000,
  maxBytes: 100000000,
  maxDurationMs: 600000,
});

const validOffsetForm = () => ({
  ...defaultOffsetPaginationForm(),
  itemsField: 'data.items',
  hasNextField: 'data.has_next',
});

const validCursorForm = () => ({
  ...defaultCursorPaginationForm(),
  itemsField: 'data.items',
  hasNextField: 'data.has_next',
  nextCursorField: 'data.next_cursor',
});

describe('slot conversion for the save payload (H03-HTTP-CURSOR R2)', () => {
  /** Narrows the union after the invalid case is asserted separately. */
  const slotsOf = (result: ReturnType<typeof paginationSlotsFor>) => result as Exclude<typeof result, 'invalid'>;

  it('carries exactly the active mode with both other slots explicitly null', () => {
    const page = slotsOf(paginationSlotsFor('paged', validForm(), validOffsetForm(), validCursorForm()));
    expect(page.httpPagination).toMatchObject({ itemsField: 'data.items' });
    expect(page.httpOffsetPagination).toBeNull();
    expect(page.httpCursorPagination).toBeNull();
    const offset = slotsOf(paginationSlotsFor('offset', validForm(), validOffsetForm(), validCursorForm()));
    expect(offset.httpOffsetPagination).toMatchObject({ offsetParam: 'offset' });
    expect(offset.httpPagination).toBeNull();
    expect(offset.httpCursorPagination).toBeNull();
    const cursor = slotsOf(paginationSlotsFor('cursor', validForm(), validOffsetForm(), validCursorForm()));
    expect(cursor.httpCursorPagination).toMatchObject({ cursorParam: 'cursor' });
    expect(cursor.httpPagination).toBeNull();
    expect(cursor.httpOffsetPagination).toBeNull();
  });

  it('preview mode stays the explicit all-null payload, never an omitted field', () => {
    expect(paginationSlotsFor('preview', validForm(), validOffsetForm(), validCursorForm())).toEqual({
      httpPagination: null,
      httpOffsetPagination: null,
      httpCursorPagination: null,
    });
  });

  it('marks an invalid active form so it can never leave the client', () => {
    expect(paginationSlotsFor('paged', validForm(), validOffsetForm(), validCursorForm())).not.toBe('invalid');
    expect(
      paginationSlotsFor('paged', { ...validForm(), itemsField: 'data items' }, validOffsetForm(), validCursorForm()),
    ).toBe('invalid');
    expect(paginationSlotsFor('offset', validForm(), { ...validOffsetForm(), limit: '0' }, validCursorForm())).toBe(
      'invalid',
    );
    expect(
      paginationSlotsFor('cursor', validForm(), validOffsetForm(), { ...validCursorForm(), nextCursorField: '' }),
    ).toBe('invalid');
  });
});

describe('binding read-mode summary (H03-HTTP-CURSOR R1 extends the offset slice A rule)', () => {
  it('never displays an offset registration as single-response preview', () => {
    expect(bindingReadModeSummary(null, offsetProtocol(100), null)).toBe('Offset 分页 · 每窗 100 行');
  });

  it('never displays a cursor registration as single-response preview', () => {
    expect(bindingReadModeSummary(null, null, cursorProtocol(100))).toBe('游标分页 · 每页 100 行');
  });

  it('keeps the page and preview summaries unchanged', () => {
    expect(bindingReadModeSummary(pageProtocol(50), null, null)).toBe('页码分页 · 每页 50 行');
    expect(bindingReadModeSummary(null, null, null)).toBe('单次响应预览');
  });

  it('defensively flags any multi registration as an anomaly', () => {
    expect(bindingReadModeSummary(pageProtocol(100), offsetProtocol(100), null)).toBe('分页登记异常');
    expect(bindingReadModeSummary(pageProtocol(100), null, cursorProtocol(100))).toBe('分页登记异常');
    expect(bindingReadModeSummary(null, offsetProtocol(100), cursorProtocol(100))).toBe('分页登记异常');
  });
});

describe('required dot-path contract', () => {
  it.each(['itemsField', 'hasNextField'] as const)('%s accepts a 128-character dot path', (field) => {
    const atLimit = 'a'.repeat(64) + '.' + 'b'.repeat(63);
    expect(atLimit.length).toBe(128);
    expect(formToProtocol({ ...validForm(), [field]: atLimit })).not.toBeNull();
  });

  it.each(['itemsField', 'hasNextField'] as const)('%s rejects a 129-character dot path locally', (field) => {
    const overLimit = 'a'.repeat(64) + '.' + 'b'.repeat(64);
    expect(overLimit.length).toBe(129);
    expect(validatePaginationForm({ ...validForm(), [field]: overLimit })).toContain('128');
    expect(formToProtocol({ ...validForm(), [field]: overLimit })).toBeNull();
  });

  it.each(['itemsField', 'hasNextField'] as const)('%s rejects empty or blank values', (field) => {
    expect(validatePaginationForm({ ...validForm(), [field]: '' })).toContain('不能为空');
    expect(validatePaginationForm({ ...validForm(), [field]: '   ' })).toContain('不能为空');
  });

  it('rejects a 65-character path segment', () => {
    const longSegment = 'a'.repeat(65);
    expect(validatePaginationForm({ ...validForm(), itemsField: longSegment })).toContain('点路径');
    expect(validatePaginationForm({ ...validForm(), itemsField: `a.${longSegment}` })).toContain('点路径');
  });
});

describe('optional page echo contract (H03-UI-VALIDATION-02)', () => {
  it('accepts a 128-character echo at the server @Size(max=128) boundary', () => {
    const atLimit = 'a'.repeat(64) + '.' + 'b'.repeat(63);
    expect(atLimit.length).toBe(128);
    expect(formToProtocol({ ...validForm(), pageEchoField: atLimit })?.pageEchoField).toBe(atLimit);
    expect(validatePaginationForm({ ...validForm(), pageEchoField: atLimit })).toBeNull();
  });

  it.each(['a'.repeat(64) + '.' + 'b'.repeat(64), ' ' + 'a'.repeat(64) + '.' + 'b'.repeat(64) + ' '])(
    'rejects a 129-character echo locally before it can be sent (%j)',
    (overLimit) => {
      expect(overLimit.trim().length).toBe(129);
      expect(validatePaginationForm({ ...validForm(), pageEchoField: overLimit })).toContain('128');
      expect(formToProtocol({ ...validForm(), pageEchoField: overLimit })).toBeNull();
    },
  );

  it.each(['', '   '])('converts a blank echo (%j) to null instead of an empty path', (echo) => {
    expect(validatePaginationForm({ ...validForm(), pageEchoField: echo })).toBeNull();
    expect(formToProtocol({ ...validForm(), pageEchoField: echo })?.pageEchoField).toBeNull();
  });
});

describe('numeric budgets', () => {
  it.each([
    ['pageSize', '0'],
    ['pageSize', '1001'],
    ['maxRequests', '0'],
    ['maxRequests', '100001'],
    ['maxRows', '10000001'],
    ['maxBytes', '1023'],
    ['maxBytes', '1000000001'],
    ['maxDurationMs', '999'],
    ['maxDurationMs', '3600001'],
  ] as const)('rejects %s = %s outside the contract range', (key, value) => {
    expect(validatePaginationForm({ ...validForm(), [key]: value })).toBeTruthy();
    expect(formToProtocol({ ...validForm(), [key]: value })).toBeNull();
  });

  it.each([
    ['pageSize', '1.5'],
    ['maxRequests', 'abc'],
    ['maxRows', 'NaN'],
    ['maxBytes', ''],
    ['maxDurationMs', ' '],
  ] as const)('rejects non-integer %s input %j', (key, value) => {
    expect(validatePaginationForm({ ...validForm(), [key]: value })).toBeTruthy();
    expect(formToProtocol({ ...validForm(), [key]: value })).toBeNull();
  });

  it('accepts the exact upper and lower bounds as integers', () => {
    const form = {
      ...validForm(),
      pageSize: '1',
      maxRequests: '100000',
      maxRows: '10000000',
      maxBytes: '1024',
      maxDurationMs: '3600000',
    };
    expect(validatePaginationForm(form)).toBeNull();
    const protocol = formToProtocol(form);
    expect(protocol).toMatchObject({
      pageSize: 1,
      maxRequests: 100000,
      maxRows: 10000000,
      maxBytes: 1024,
      maxDurationMs: 3600000,
    });
  });

  it('accepts the exact lower bounds as integers', () => {
    const form = {
      ...validForm(),
      pageSize: '1000',
      maxRequests: '1',
      maxRows: '1',
      maxBytes: '1000000000',
      maxDurationMs: '1000',
    };
    expect(validatePaginationForm(form)).toBeNull();
  });
});

describe('parameter names', () => {
  it('rejects empty or overlong parameter names', () => {
    expect(validatePaginationForm({ ...validForm(), pageParam: '' })).toContain('参数名');
    expect(validatePaginationForm({ ...validForm(), pageSizeParam: 'a'.repeat(65) })).toContain('参数名');
  });

  it('round-trips an existing registration through the form', () => {
    const protocol = formToProtocol({ ...validForm(), pageEchoField: ' data.page ' })!;
    const echoed = formToProtocol(
      Object.fromEntries(
        Object.entries({
          ...defaultPaginationForm(),
          itemsField: protocol!.itemsField,
          hasNextField: protocol!.hasNextField,
          pageEchoField: protocol!.pageEchoField ?? '',
          pageParam: protocol!.pageParam,
          pageSizeParam: protocol!.pageSizeParam,
          pageSize: String(protocol!.pageSize),
          maxRequests: String(protocol!.maxRequests),
          maxRows: String(protocol!.maxRows),
          maxBytes: String(protocol!.maxBytes),
          maxDurationMs: String(protocol!.maxDurationMs),
        }),
      ) as ReturnType<typeof defaultPaginationForm>,
    );
    expect(echoed).toEqual(protocol);
  });
});

describe('offset form contract (H03-HTTP-OFFSET slice B, mirrors DataContract.HttpOffsetPagination)', () => {
  it('submits a valid offset form as the offset protocol only', () => {
    const protocol = offsetFormToProtocol({ ...validOffsetForm(), offsetEchoField: 'data.offset' });
    expect(protocol).toEqual({ ...offsetProtocol(100), offsetEchoField: 'data.offset' });
  });

  it.each(['itemsField', 'hasNextField'] as const)('%s accepts a 128-character dot path', (field) => {
    const atLimit = 'a'.repeat(64) + '.' + 'b'.repeat(63);
    expect(atLimit.length).toBe(128);
    expect(offsetFormToProtocol({ ...validOffsetForm(), [field]: atLimit })).not.toBeNull();
  });

  it.each(['itemsField', 'hasNextField'] as const)('%s rejects a 129-character dot path locally', (field) => {
    const overLimit = 'a'.repeat(64) + '.' + 'b'.repeat(64);
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), [field]: overLimit })).toContain('128');
    expect(offsetFormToProtocol({ ...validOffsetForm(), [field]: overLimit })).toBeNull();
  });

  it.each(['itemsField', 'hasNextField'] as const)('%s rejects empty, blank and illegal characters', (field) => {
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), [field]: '' })).toContain('不能为空');
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), [field]: '  ' })).toContain('不能为空');
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), [field]: 'data.it em' })).toContain('点路径');
    expect(offsetFormToProtocol({ ...validOffsetForm(), [field]: 'data items' })).toBeNull();
  });

  it('accepts a 128-character offset echo and converts a blank echo to null', () => {
    const atLimit = 'a'.repeat(64) + '.' + 'b'.repeat(63);
    expect(offsetFormToProtocol({ ...validOffsetForm(), offsetEchoField: atLimit })?.offsetEchoField).toBe(atLimit);
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), offsetEchoField: '   ' })).toBeNull();
    expect(offsetFormToProtocol({ ...validOffsetForm(), offsetEchoField: ' ' })?.offsetEchoField).toBeNull();
  });

  it('rejects an overlong or malformed offset echo locally', () => {
    const overLimit = 'a'.repeat(64) + '.' + 'b'.repeat(64);
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), offsetEchoField: overLimit })).toContain('128');
    expect(offsetFormToProtocol({ ...validOffsetForm(), offsetEchoField: overLimit })).toBeNull();
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), offsetEchoField: 'data.off set' })).toContain(
      'offset 回显字段',
    );
  });

  it('rejects empty, overlong and non-token parameter names', () => {
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), offsetParam: '' })).toContain('offset 参数名');
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), offsetParam: 'offset value' })).toContain(
      'offset 参数名',
    );
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), limitParam: 'b'.repeat(65) })).toContain(
      'limit 参数名',
    );
    expect(offsetFormToProtocol({ ...validOffsetForm(), limitParam: 'not a token' })).toBeNull();
  });

  it.each([
    ['limit', '0'],
    ['limit', '1001'],
    ['maxRequests', '0'],
    ['maxRequests', '100001'],
    ['maxRows', '10000001'],
    ['maxBytes', '1023'],
    ['maxBytes', '1000000001'],
    ['maxDurationMs', '999'],
    ['maxDurationMs', '3600001'],
  ] as const)('rejects %s = %s outside the contract range', (key, value) => {
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), [key]: value })).toBeTruthy();
    expect(offsetFormToProtocol({ ...validOffsetForm(), [key]: value })).toBeNull();
  });

  it.each([
    ['limit', '1.5'],
    ['maxRequests', 'abc'],
    ['maxRows', 'NaN'],
    ['maxBytes', ''],
    ['maxDurationMs', ' '],
  ] as const)('rejects non-integer %s input %j', (key, value) => {
    expect(validateOffsetPaginationForm({ ...validOffsetForm(), [key]: value })).toBeTruthy();
    expect(offsetFormToProtocol({ ...validOffsetForm(), [key]: value })).toBeNull();
  });

  it('accepts the exact budget boundaries as integers', () => {
    const form = {
      ...validOffsetForm(),
      limit: '1',
      maxRequests: '100000',
      maxRows: '10000000',
      maxBytes: '1024',
      maxDurationMs: '3600000',
    };
    expect(validateOffsetPaginationForm(form)).toBeNull();
    expect(offsetFormToProtocol(form)).toMatchObject({
      limit: 1,
      maxRequests: 100000,
      maxRows: 10000000,
      maxBytes: 1024,
      maxDurationMs: 3600000,
    });
    const upperForm = {
      ...validOffsetForm(),
      limit: '1000',
      maxRequests: '1',
      maxRows: '1',
      maxBytes: '1000000000',
      maxDurationMs: '1000',
    };
    expect(validateOffsetPaginationForm(upperForm)).toBeNull();
  });

  it('does not apply page-form fields to the offset form and vice versa', () => {
    // a page form with a valid pageParam must not satisfy the offset parameter contract
    const pageOnly = { ...defaultPaginationForm(), itemsField: 'data.items', hasNextField: 'data.has_next' };
    // @ts-expect-error deliberately mixing shapes proves the types stay separate
    expect(() => validateOffsetPaginationForm(pageOnly)).toThrow();
    const offsetDefaults = defaultOffsetPaginationForm();
    expect(Object.keys(offsetDefaults)).not.toContain('pageSize');
    expect(Object.keys(offsetDefaults)).not.toContain('pageParam');
  });

  it('round-trips an existing offset registration through the form', () => {
    const protocol = offsetFormToProtocol({ ...validOffsetForm(), offsetEchoField: ' data.offset ' })!;
    const form = offsetProtocolToForm(protocol);
    expect(form).toMatchObject({
      itemsField: 'data.items',
      hasNextField: 'data.has_next',
      offsetEchoField: 'data.offset',
      offsetParam: 'offset',
      limitParam: 'limit',
      limit: '100',
    });
    expect(offsetFormToProtocol(form)).toEqual(protocol);
  });

  it('echoes an absent registration back as editable defaults', () => {
    const form = offsetProtocolToForm(null);
    expect(form.offsetParam).toBe('offset');
    expect(form.limit).toBe('100');
    expect(form.itemsField).toBe('');
    expect(validateOffsetPaginationForm(form)).toContain('不能为空');
  });
});

describe('cursor form contract (H03-HTTP-CURSOR R1, mirrors DataContract.HttpCursorPagination)', () => {
  it('submits a valid cursor form as the cursor protocol only', () => {
    const protocol = cursorFormToProtocol({ ...validCursorForm(), pageSizeParam: 'limit' });
    expect(protocol).toEqual({ ...cursorProtocol(100), pageSizeParam: 'limit' });
  });

  it.each(['itemsField', 'hasNextField', 'nextCursorField'] as const)('%s rejects overlong paths locally', (field) => {
    const overLimit = 'a'.repeat(64) + '.' + 'b'.repeat(64);
    expect(overLimit.length).toBe(129);
    expect(validateCursorPaginationForm({ ...validCursorForm(), [field]: overLimit })).toContain('128');
    expect(cursorFormToProtocol({ ...validCursorForm(), [field]: overLimit })).toBeNull();
  });

  it.each(['itemsField', 'hasNextField', 'nextCursorField'] as const)(
    '%s rejects empty and malformed values',
    (field) => {
      expect(validateCursorPaginationForm({ ...validCursorForm(), [field]: '' })).toContain('不能为空');
      expect(validateCursorPaginationForm({ ...validCursorForm(), [field]: 'data.it em' })).toContain('点路径');
      expect(cursorFormToProtocol({ ...validCursorForm(), [field]: '  ' })).toBeNull();
    },
  );

  it('requires the next-cursor field with its own message', () => {
    expect(validateCursorPaginationForm({ ...validCursorForm(), nextCursorField: '' })).toContain(
      '下一页游标字段不能为空',
    );
    expect(validateCursorPaginationForm({ ...validCursorForm(), nextCursorField: 'data.next cursor' })).toContain(
      '下一页游标字段必须是点路径',
    );
  });

  it('rejects empty, overlong and non-token parameter names', () => {
    expect(validateCursorPaginationForm({ ...validCursorForm(), cursorParam: '' })).toContain('游标参数名');
    expect(validateCursorPaginationForm({ ...validCursorForm(), cursorParam: 'cursor value' })).toContain('游标参数名');
    expect(validateCursorPaginationForm({ ...validCursorForm(), pageSizeParam: 'b'.repeat(65) })).toContain(
      '页大小参数名',
    );
    expect(cursorFormToProtocol({ ...validCursorForm(), cursorParam: 'not a token' })).toBeNull();
  });

  it('treats a blank page-size parameter as "never send" (null), keeping it optional', () => {
    expect(validateCursorPaginationForm({ ...validCursorForm(), pageSizeParam: '' })).toBeNull();
    expect(validateCursorPaginationForm({ ...validCursorForm(), pageSizeParam: '  ' })).toBeNull();
    expect(cursorFormToProtocol({ ...validCursorForm(), pageSizeParam: '  ' })?.pageSizeParam).toBeNull();
    expect(cursorFormToProtocol({ ...validCursorForm(), pageSizeParam: 'limit' })?.pageSizeParam).toBe('limit');
  });

  it.each([
    ['pageSize', '0'],
    ['pageSize', '1001'],
    ['maxRequests', '0'],
    ['maxRequests', '100001'],
    ['maxRows', '10000001'],
    ['maxBytes', '1023'],
    ['maxBytes', '1000000001'],
    ['maxDurationMs', '999'],
    ['maxDurationMs', '3600001'],
  ] as const)('rejects %s = %s outside the contract range', (key, value) => {
    expect(validateCursorPaginationForm({ ...validCursorForm(), [key]: value })).toBeTruthy();
    expect(cursorFormToProtocol({ ...validCursorForm(), [key]: value })).toBeNull();
  });

  it.each([
    ['pageSize', '1.5'],
    ['maxRequests', 'abc'],
    ['maxRows', 'NaN'],
    ['maxBytes', ''],
    ['maxDurationMs', ' '],
  ] as const)('rejects non-integer %s input %j', (key, value) => {
    expect(validateCursorPaginationForm({ ...validCursorForm(), [key]: value })).toBeTruthy();
    expect(cursorFormToProtocol({ ...validCursorForm(), [key]: value })).toBeNull();
  });

  it('accepts the exact budget boundaries as integers', () => {
    const form = {
      ...validCursorForm(),
      pageSize: '1',
      maxRequests: '100000',
      maxRows: '10000000',
      maxBytes: '1024',
      maxDurationMs: '3600000',
    };
    expect(validateCursorPaginationForm(form)).toBeNull();
    expect(cursorFormToProtocol(form)).toMatchObject({
      pageSize: 1,
      maxRequests: 100000,
      maxRows: 10000000,
      maxBytes: 1024,
      maxDurationMs: 3600000,
    });
    const upperForm = {
      ...validCursorForm(),
      pageSize: '1000',
      maxRequests: '1',
      maxRows: '1',
      maxBytes: '1000000000',
      maxDurationMs: '1000',
    };
    expect(validateCursorPaginationForm(upperForm)).toBeNull();
  });

  it('does not reuse page/offset form fields for the cursor form', () => {
    const cursorDefaults = defaultCursorPaginationForm();
    expect(Object.keys(cursorDefaults)).not.toContain('pageParam');
    expect(Object.keys(cursorDefaults)).not.toContain('offsetParam');
    expect(Object.keys(cursorDefaults)).not.toContain('pageEchoField');
    expect(Object.keys(cursorDefaults)).not.toContain('offsetEchoField');
  });

  it('round-trips an existing cursor registration through the form', () => {
    const protocol = cursorFormToProtocol({ ...validCursorForm(), pageSizeParam: 'limit' })!;
    const form = cursorProtocolToForm(protocol);
    expect(form).toMatchObject({
      itemsField: 'data.items',
      hasNextField: 'data.has_next',
      nextCursorField: 'data.next_cursor',
      cursorParam: 'cursor',
      pageSizeParam: 'limit',
      pageSize: '100',
    });
    expect(cursorFormToProtocol(form)).toEqual(protocol);
  });

  it('echoes an absent registration back as editable defaults', () => {
    const form = cursorProtocolToForm(null);
    expect(form.cursorParam).toBe('cursor');
    expect(form.pageSize).toBe('100');
    expect(form.itemsField).toBe('');
    expect(validateCursorPaginationForm(form)).toContain('不能为空');
  });
});
