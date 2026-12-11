import { Fragment, useCallback, useEffect, useRef, useState } from 'react';
import { changeFormValue, emptyFormValue, evaluateForm } from '../pageFormRules';
import type { PageComponent, PageField } from '../pageSchema';
import { readModule } from '../adminApi';
import { PageRemoteSelect } from './PageRemoteSelect';
import { readPagePath } from './pageReadPath';
import { numericFieldError } from '../pageNumericFields';
import { initialFieldValue, repeatableFieldError } from '../pageRepeatableFields';
import { PageInputField } from './PageInputField';
import { dateRangeError } from '../pageDateRanges';
import { PageRepeatableField } from './PageRepeatableField';
import { PageAttachmentField } from './PageAttachmentField';
import type { PageAttachment } from '../pageAttachments';
import { PagePlayerPicker } from './PagePlayerPicker';

function initialValues(fields: PageField[]) {
  return Object.fromEntries(fields.map((field) => [field.key, initialFieldValue(field)]));
}

export function PageForm({
  component,
  loading,
  disabled,
  preview,
  onSubmit,
}: {
  component: PageComponent;
  loading: boolean;
  disabled: boolean;
  preview: boolean;
  onSubmit: (params: Record<string, unknown>) => void;
}) {
  const fields = component.fields ?? [];
  const [values, setValues] = useState<Record<string, unknown>>(() => initialValues(fields));
  const [errors, setErrors] = useState<string[]>([]);
  const [resetVersion, setResetVersion] = useState(0);
  const [checking, setChecking] = useState(false);
  const uploads = useRef(new Set<string>());
  const [uploadCount, setUploadCount] = useState(0);
  const onFileBusy = useCallback((field: string, busy: boolean) => {
    if (busy) uploads.current.add(field);
    else uploads.current.delete(field);
    setUploadCount(uploads.current.size);
  }, []);
  const validation = useRef<AbortController | undefined>(undefined);
  useEffect(() => {
    if (disabled && validation.current) {
      validation.current.abort();
      validation.current = undefined;
      setChecking(false);
    }
  }, [disabled]);
  useEffect(() => () => validation.current?.abort(), []);
  let state: ReturnType<typeof evaluateForm>;
  try {
    state = evaluateForm(fields, values);
  } catch (failure) {
    return <p className="panel dynamic-error">{(failure as Error).message}</p>;
  }

  async function submit(active: Record<string, unknown>, visible: typeof state.visible) {
    const parameters = { ...active };
    for (const field of visible) {
      if (field.type === 'attachment') parameters[field.key] = (active[field.key] as PageAttachment | undefined)?.id;
    }
    const checks = visible.filter(({ key, remote }) => remote?.validation && !emptyFormValue(active[key]));
    if (!checks.length) {
      onSubmit(parameters);
      return;
    }
    const controller = new AbortController();
    validation.current = controller;
    setChecking(true);
    const results = await Promise.all(
      checks.map(async ({ key, label, remote }) => {
        const lookup = remote!.validation!;
        try {
          const response = await readModule(
            lookup.moduleKey,
            { [lookup.parameter]: parameters[key] },
            controller.signal,
          );
          if (readPagePath(response, lookup.path) !== true) return `${label || key}未通过远程校验`;
        } catch {
          return `${label || key}校验失败，请重试`;
        }
      }),
    );
    if (controller.signal.aborted) return;
    validation.current = undefined;
    setChecking(false);
    const failures = results.filter((error): error is string => !!error);
    setErrors(failures);
    if (!failures.length) onSubmit(parameters);
  }

  function update(key: string, value: unknown) {
    validation.current?.abort();
    validation.current = undefined;
    setChecking(false);
    setValues((current) => changeFormValue(fields, current, key, value));
    setErrors([]);
  }
  function reset() {
    validation.current?.abort();
    validation.current = undefined;
    setChecking(false);
    setErrors([]);
    setValues(initialValues(fields));
    setResetVersion((current) => current + 1);
  }
  return (
    <div className="panel dynamic-component">
      <h3>{component.title || '填写信息'}</h3>
      <form
        className="config-form"
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          if (disabled || loading || validation.current || uploads.current.size) return;
          const next = state.visible.flatMap((field) => {
            if (field.disabled) return [];
            const value = state.active[field.key];
            const error =
              field.required && emptyFormValue(value)
                ? `${field.label || field.key}不能为空`
                : (numericFieldError(field, value) ??
                  dateRangeError(field, value) ??
                  repeatableFieldError(field, value) ??
                  (field.type === 'attachment' &&
                  !emptyFormValue(value) &&
                  Date.parse((value as PageAttachment).expiresAt) <= Date.now()
                    ? `${field.label || field.key}已到期，请重新上传`
                    : undefined));
            return error ? [error] : [];
          });
          setErrors(next);
          if (!next.length) void submit(state.active, state.visible);
        }}
      >
        <Fragment key={resetVersion}>
          {state.visible.map((field) => {
            if (field.type === 'playerSelect')
              return (
                <PagePlayerPicker
                  key={field.key}
                  field={field}
                  value={typeof values[field.key] === 'string' ? (values[field.key] as string) : ''}
                  disabled={disabled || loading || field.disabled}
                  preview={preview}
                  onChange={(id) => update(field.key, id)}
                />
              );
            if (field.type === 'attachment')
              return (
                <PageAttachmentField
                  key={field.key}
                  field={field}
                  file={emptyFormValue(values[field.key]) ? undefined : (values[field.key] as PageAttachment)}
                  disabled={
                    disabled || loading || preview || field.disabled || component.dataSource?.type !== 'command'
                  }
                  onBusy={onFileBusy}
                  onChange={(file) => update(field.key, file)}
                />
              );
            const lookup = field.remote?.options;
            const parent = lookup?.fromField ? state.active[lookup.fromField] : undefined;
            if (lookup || field.type === 'zoneSelect' || field.type === 'itemSelect')
              return (
                <PageRemoteSelect
                  key={JSON.stringify([field.key, parent, field.disabled, preview])}
                  field={field}
                  lookup={lookup}
                  parent={parent}
                  value={state.active[field.key]}
                  preview={preview}
                  onChange={(value) => update(field.key, value)}
                />
              );
            const props = { field, value: values[field.key], onChange: (value: unknown) => update(field.key, value) };
            if (field.type === 'repeatable')
              return <PageRepeatableField key={field.key} preview={preview} {...props} />;
            return <PageInputField key={field.key} {...props} />;
          })}
        </Fragment>
        {errors.map((error) => (
          <p className="error" role="alert" key={error}>
            {error}
          </p>
        ))}
        <div className="toolbar">
          <button className="primary" type="submit" disabled={loading || disabled || checking || !!uploadCount}>
            {checking ? '校验中…' : loading ? '提交中…' : '提交'}
          </button>
          <button className="outline" type="button" disabled={loading || disabled || !!uploadCount} onClick={reset}>
            重置表单
          </button>
        </div>
      </form>
    </div>
  );
}
