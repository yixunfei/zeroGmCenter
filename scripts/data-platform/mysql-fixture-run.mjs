// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — 夹具执行器（统一流程）。
// runMysqlFixture(query, schema)：预检 → 写入计划 → 逐阶段发送 → 锚点/聚合/摘要验收。
// `query(sql)` 传输由调用方注入（真实 CLI 或测试观察器）；写入经 `execute(sqls)`，
// 后者必须返回受影响行数之和；执行器保证任何预检失败时写入计数为零。

import { EXPECTED_AGGREGATES, SNAPSHOT_COLUMNS } from './mysql-fixture-constants.mjs';
import { parseSnapshot } from './mysql-fixture-snapshot.mjs';
import { validateSchemaName } from './mysql-fixture-policy.mjs';
import { createDeadline, withinDeadline } from './mysql-fixture-budget.mjs';
import { anchorSql, fixtureAggregateSql, snapshotSql, writeStageNames } from './mysql-fixture-sql.mjs';
import { PrecheckError, precheck, writePlan } from './mysql-fixture-precheck.mjs';

export class FixtureFailure extends Error {
  constructor(stage, detail) {
    super(`fixture ${stage}: ${detail}`);
    this.stage = stage;
    this.detail = detail;
  }
}

const readOneRow = async (query, sql, label) => {
  const rows = await query(sql);
  if (!Array.isArray(rows) || rows.length !== 1 || rows[0] == null)
    throw new FixtureFailure(label, 'expected exactly one result row');
  return rows[0];
};

const readAnchor = async (query) => {
  const row = await readOneRow(query, anchorSql(), 'anchor');
  for (const key of ['base_bad', 'p2_bad', 's1_bad']) {
    if (typeof row[key] !== 'string' || !/^\d+$/.test(row[key]))
      throw new FixtureFailure('anchor', `unparsable ${key} ${JSON.stringify(row[key])}`);
    if (BigInt(row[key]) !== 0n)
      throw new FixtureFailure('anchor', `${key}=${row[key]} (fixture identity/count/value mismatch)`);
  }
};

const readAggregates = async (query) => {
  const row = await readOneRow(query, fixtureAggregateSql(), 'aggregate');
  for (const [key, expected] of Object.entries(EXPECTED_AGGREGATES)) {
    const actual = row[key];
    if (typeof actual !== 'string')
      throw new FixtureFailure('aggregate', `unparsable ${key} ${JSON.stringify(actual)}`);
    if (normalizeDecimal(actual) !== normalizeDecimal(expected))
      throw new FixtureFailure('aggregate', `${key}=${actual}, expected ${expected}`);
  }
};

// 字符串十进制比较：去前导零/尾随零，不经 number。
const normalizeDecimal = (value) => {
  if (!/^-?\d+(\.\d+)?$/.test(value))
    throw new FixtureFailure('aggregate', `unparsable decimal ${JSON.stringify(value)}`);
  const negative = value.startsWith('-');
  const [int, frac = ''] = value.replace(/^-/, '').split('.');
  const trimmedInt = int.replace(/^0+(?=\d)/, '');
  const trimmedFrac = frac.replace(/0+$/, '');
  const normalized = trimmedFrac ? `${trimmedInt}.${trimmedFrac}` : trimmedInt;
  return negative ? `-${normalized}` : normalized;
};

const rereadSnapshot = async (query, table, columns) => {
  const rows = await query(snapshotSql(table, columns));
  return parseSnapshot(rows, (detail) => new FixtureFailure('snapshot', `${table}: ${detail}`));
};

// 统一入口。返回 { ok, writes, stages, reason }；非零退出由 CLI 决定。
export async function runMysqlFixture(query, execute, schema, { budget = createDeadline() } = {}) {
  const writes = { count: 0, stages: [] };
  const report = { ok: false, writes, schema };
  try {
    validateSchemaName(schema);
    const rawQuery = query;
    query = (sql) => withinDeadline(budget, 'query', () => rawQuery(sql));
    budget.check('fixture-start');
    const pre = await precheck(query, schema);
    const plan = writePlan(pre);
    for (const step of plan) {
      if (!writeStageNames.includes(step.stage)) throw new FixtureFailure('plan', `unknown stage ${step.stage}`);
      budget.check(step.stage);
      const affected = await execute(step.sqls);
      if (!Number.isSafeInteger(affected) || affected < 0)
        throw new FixtureFailure(step.stage, 'execute returned invalid affected count');
      writes.count += affected;
      writes.stages.push({ stage: step.stage, affected });
      budget.check(step.stage);
    }
    await readAnchor(query);
    await readAggregates(query);
    for (const table of ['players', 'players_s1']) {
      if (pre.before[table].absent) continue; // absent 分支：不与 EMPTY 机械相比
      const after = await rereadSnapshot(query, table, SNAPSHOT_COLUMNS);
      if (after.n !== pre.before[table].n || after.digest !== pre.before[table].digest)
        throw new FixtureFailure(
          'snapshot',
          `${table} non-fixture summary changed (n ${pre.before[table].n}->${after.n})`,
        );
    }
    budget.check('fixture-complete');
    report.ok = true;
    return report;
  } catch (error) {
    if (error instanceof PrecheckError) {
      report.reason = `precheck ${error.stage}: ${error.detail}`;
      return report;
    }
    if (error instanceof FixtureFailure) {
      report.reason = `${error.stage}: ${error.detail}`;
      return report;
    }
    report.reason = `transport: ${error.message}`;
    return report;
  }
}
