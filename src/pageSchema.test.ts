import { describe, expect, it } from 'vitest';
import { createComponent, parsePageSchema, serializePageSchema, templates, validatePageSchema } from './pageSchema';
import { outlineTree } from './pageOutline';

describe('page schema builder', () => {
  it('serializes templates and restores layout', () => {
    const json = serializePageSchema(templates.player.schema);
    const parsed = parsePageSchema(json);
    expect(parsed.layout.columns).toBe(12);
    expect(parsed.components).toHaveLength(2);
    expect(parsed.components[0].dataSource?.moduleKey).toBe('players');
  });

  it('creates components with safe defaults and validates editable fields', () => {
    const form = createComponent('form');
    expect(form.fields?.[0].required).toBe(true);
    const validForm = { ...form, dataSource: { type: 'module' as const, moduleKey: 'mails' } };
    expect(validatePageSchema({ version: 1, layout: { columns: 12 }, components: [validForm] })).toEqual([]);
    expect(
      validatePageSchema({ version: 1, layout: { columns: 12 }, components: [{ ...validForm, id: '' }] }),
    ).toContain('components[0].id 不能为空');
  });

  it('rejects duplicate ids, missing source and invalid spans', () => {
    const component = { ...createComponent('table'), id: 'same' };
    const errors = validatePageSchema({
      version: 1,
      layout: { columns: 12 },
      components: [component, { ...component }],
    });
    expect(errors).toContain('components[1].id 不能重复');
    expect(errors).toContain('components[0].dataSource 不能为空');
  });

  it('requires a saved query and a single display field for record progress', () => {
    const component = {
      ...createComponent('record'),
      recordMode: 'progress' as const,
      dataSource: { type: 'query' as const, id: 12, version: 0 },
      columns: [{ key: 'progress', label: '当前进度' }],
    };
    const schema = { version: 1 as const, layout: { columns: 12 }, components: [component] };
    expect(validatePageSchema(schema)).toEqual([]);
    component.columns.push({ key: 'player', label: '角色' });
    expect(validatePageSchema(schema)).toContain('components[0] 的记录展示需要保存的查询，状态和进度只可选择一个字段');
  });

  it('keeps text identifiers exact and rejects cyclic query trees', () => {
    const config = { mode: 'tree', id: 'id', parent: 'parent', label: 'label' } as const;
    const id = '9007199254740993';
    const tree = outlineTree(
      [
        { id, parent: null, label: '根节点' },
        { id: 2, parent: id, label: '子节点' },
        { id: 3, parent: 'missing', label: '独立分支' },
      ],
      config,
    );
    expect(tree).toEqual({
      detached: true,
      roots: [
        { id, label: '根节点', children: [{ id: '2', label: '子节点', children: [] }] },
        { id: '3', label: '独立分支', children: [] },
      ],
    });
    expect(
      outlineTree(
        [
          { id: 1, parent: 2 },
          { id: 2, parent: 1 },
        ],
        config,
      ),
    ).toEqual({ error: '查询树包含循环依赖' });
  });
});
