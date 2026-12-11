// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — 只读预检与写入计划。
// 时序（D05 §2.4）：G0/G0' → LAYOUT → 类型 → 基础列/身份 → 前置摘要；
// 全部成功才允许写入。任一失败：两表写入计数为零。
// 传输通过 `query` 注入（真实 CLI 与测试用同一逻辑）。

import { parseSnapshot } from './mysql-fixture-snapshot.mjs';
import { validateSchemaName } from './mysql-fixture-policy.mjs';
import {
  BASE_COLUMNS,
  NEW_COLUMNS,
  NEW_TYPES,
  P2_FIRST_ID,
  P2_LAST_ID,
  PLAYERS_FIXTURE_IDENTITIES,
  S1_FIXTURE_IDENTITIES,
} from './mysql-fixture-constants.mjs';
import {
  addColumnSql,
  backfillPlayersSql,
  backfillS1Sql,
  copyS1Sql,
  createPlayersSql,
  createS1LikeSql,
  insertBaseRowsSql,
  insertP2RowsSql,
  retainedIdentitySql,
  snapshotSql,
  tableExistsSql,
  tableLayoutSql,
  typeMismatchSql,
} from './mysql-fixture-sql.mjs';

export class PrecheckError extends Error {
  constructor(stage, detail) {
    super(`precheck ${stage}: ${detail}`);
    this.stage = stage;
    this.detail = detail;
  }
}

const readSingleInt = async (query, sql, label) => {
  const rows = await query(sql);
  if (!Array.isArray(rows) || rows.length !== 1 || rows[0] == null)
    throw new PrecheckError(label, 'expected exactly one result row');
  const raw = rows[0].n;
  if (typeof raw !== 'string' || !/^\d+$/.test(raw))
    throw new PrecheckError(label, `unparsable count ${JSON.stringify(raw)}`);
  const n = BigInt(raw);
  if (n !== 0n && n !== 1n) throw new PrecheckError(label, `existence must be 0/1, got ${n}`);
  return n;
};

const readSnapshot = async (query, sql, label) => {
  const rows = await query(sql);
  return parseSnapshot(rows, (detail) => new PrecheckError(label, detail));
};

const readLayout = async (query, sql, label) => {
  const rows = await query(sql);
  if (!Array.isArray(rows)) throw new PrecheckError(label, 'unparsable layout rows');
  const columns = {};
  for (const row of rows) {
    if (
      row == null ||
      typeof row.column_name !== 'string' ||
      typeof row.data_type !== 'string' ||
      typeof row.column_type !== 'string'
    )
      throw new PrecheckError(label, `unparsable layout row ${JSON.stringify(row)}`);
    columns[row.column_name] = {
      dataType: row.data_type,
      columnType: row.column_type,
    };
  }
  return columns;
};

const checkTypeMismatches = async (query, schema, table) => {
  const sql = typeMismatchSql(schema, table);
  const rows = await query(sql);
  if (!Array.isArray(rows)) throw new PrecheckError('layout', `unparsable type rows for ${table}`);
  if (rows.length > 0) {
    const first = rows[0];
    throw new PrecheckError(
      'layout',
      `${table}.${first.column_name} has ${first.column_type}, expected ${NEW_TYPES[first.column_name] ?? first.data_type}`,
    );
  }
};

const checkBaseColumns = (table, columns) => {
  const missing = BASE_COLUMNS.filter((name) => !(name in columns));
  if (missing.length > 0) throw new PrecheckError('layout', `${table} missing base columns ${missing.join(',')}`);
};

const checkRetainedIdentities = async (query, schema, table) => {
  const rows = await query(retainedIdentitySql(schema, table));
  if (!Array.isArray(rows)) throw new PrecheckError('identity', `unparsable identity rows for ${table}`);
  const expected = new Map(
    (table === 'players' ? PLAYERS_FIXTURE_IDENTITIES : S1_FIXTURE_IDENTITIES).map((row) => [
      BigInt(row.id),
      `${row.gameKey}/${row.serverId}`,
    ]),
  );
  if (table === 'players') for (let id = P2_FIRST_ID; id <= P2_LAST_ID; id += 1) expected.set(BigInt(id), 'p2/p2');
  for (const row of rows) {
    if (row == null || typeof row.id !== 'string' || !/^\d+$/.test(row.id))
      throw new PrecheckError('identity', `unparsable identity row ${JSON.stringify(row)}`);
    const id = BigInt(row.id);
    const identity = `${row.game_key ?? 'NULL'}/${row.server_id ?? 'NULL'}`;
    if (expected.get(id) !== identity)
      throw new PrecheckError(
        'identity',
        `${table} id=${row.id} occupied by ${identity}, expected ${expected.get(id) ?? 'free'}`,
      );
  }
};

const snapshotFor = async (query, table, exists, columns) => {
  if (!exists) return { n: 0n, digest: 'EMPTY', absent: true };
  return { ...(await readSnapshot(query, snapshotSql(table, columns), `snapshot:${table}`)), absent: false };
};

// 预检 + 前置摘要。任何失败抛 PrecheckError，写入计数为零。
export async function precheck(query, schema) {
  validateSchemaName(schema);
  const exists = {};
  for (const table of ['players', 'players_s1'])
    exists[table] = (await readSingleInt(query, tableExistsSql(schema, table), `exists:${table}`)) === 1n;

  const layout = {};
  for (const table of ['players', 'players_s1']) {
    if (!exists[table]) continue;
    layout[table] = await readLayout(query, tableLayoutSql(schema, table), `layout:${table}`);
    await checkTypeMismatches(query, schema, table);
    checkBaseColumns(table, layout[table]);
  }
  for (const table of ['players', 'players_s1']) if (exists[table]) await checkRetainedIdentities(query, schema, table);

  const before = {};
  for (const table of ['players', 'players_s1'])
    before[table] = await snapshotFor(query, table, exists[table], exists[table] ? Object.keys(layout[table]) : []);

  return { exists, layout, before };
}

// 唯一写入计划（D05 §2.4 分支表）。仅在预检成功后调用。
// 阶段顺序：建/升级 players → 基础行 → 建/升级 s1 → s1 拷贝 → 425 行 → players 补空 → s1 补空。
export function writePlan(pre) {
  const steps = [];
  const playersColumns = pre.exists.players ? Object.keys(pre.layout.players) : [];
  const s1Columns = pre.exists.players_s1 ? Object.keys(pre.layout.players_s1) : [];

  if (!pre.exists.players) steps.push({ stage: 'create-players', sqls: [createPlayersSql()] });
  else {
    const adds = NEW_COLUMNS.filter((c) => !playersColumns.includes(c)).map((c) => addColumnSql('players', c));
    if (adds.length > 0) steps.push({ stage: 'add-players-columns', sqls: adds });
  }

  steps.push({ stage: 'insert-base-rows', sqls: [insertBaseRowsSql()] });

  if (!pre.exists.players_s1) steps.push({ stage: 'create-s1', sqls: [createS1LikeSql()] });
  else {
    const adds = NEW_COLUMNS.filter((c) => !s1Columns.includes(c)).map((c) => addColumnSql('players_s1', c));
    if (adds.length > 0) steps.push({ stage: 'add-s1-columns', sqls: adds });
  }

  steps.push({ stage: 'copy-s1', sqls: [copyS1Sql()] });
  steps.push({ stage: 'insert-p2-rows', sqls: [insertP2RowsSql()] });
  steps.push({ stage: 'backfill-players', sqls: backfillPlayersSql() });
  steps.push({ stage: 'backfill-s1', sqls: backfillS1Sql() });
  return steps;
}
