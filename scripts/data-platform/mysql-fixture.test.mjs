// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — Node 定向测试。
// 覆盖：SQL 投影/身份/写入计划、预检门禁与次序、坏解析与传输失败、零写入时序。
// 传输为注入的脚本化响应器，用于观察真实执行器的命令次序与门禁，不模拟 MySQL 语义。

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { URL } from 'node:url';
import {
  anchorSql,
  fixtureAggregateSql,
  projectionFor,
  snapshotSql,
  copyS1Sql,
  insertP2RowsSql,
  backfillPlayersSql,
} from './mysql-fixture-sql.mjs';
import { PrecheckError, precheck, writePlan } from './mysql-fixture-precheck.mjs';
import { runMysqlFixture } from './mysql-fixture-run.mjs';
import { createMysqlTransport, validateSchemaName } from './mysql-fixture-transport.mjs';
import { BASE_COLUMNS, NEW_COLUMNS, SNAPSHOT_COLUMNS } from './mysql-fixture-constants.mjs';

const OLD8 = [...BASE_COLUMNS];
const FULL11 = [...SNAPSHOT_COLUMNS];

// —— SQL 生成 ————————————————————————————————————————

test('projection: old-8 layout uses column AS for present, constant NULL AS for missing', () => {
  const projection = projectionFor('players', OLD8);
  const parts = projection.split(', ');
  assert.equal(parts.length, 11);
  for (const column of OLD8) assert.ok(parts.includes(`${column} AS ${column}`));
  for (const column of NEW_COLUMNS) assert.ok(parts.includes(`NULL AS ${column}`));
});

test('projection: missing columns never referenced in inner SELECT (no CASE/COALESCE touch)', () => {
  const sql = snapshotSql('players', OLD8);
  const inner = sql.slice(sql.indexOf('SELECT id AS id'), sql.indexOf(') AS canon'));
  for (const column of NEW_COLUMNS) {
    const occurrences = inner.split(column).length - 1;
    assert.equal(occurrences, 1, `${column} referenced ${occurrences}x in inner projection`);
    assert.ok(inner.includes(`NULL AS ${column}`));
  }
  assert.ok(!/CASE|COALESCE/.test(inner));
});

test('snapshot: outer digest uses column refs only for present columns, ~N~ placeholders otherwise', () => {
  const sql = snapshotSql('players', [...OLD8, 'amount_dec']);
  assert.ok(sql.includes("COALESCE(CAST(amount_dec AS CHAR),'~N~')"));
  assert.ok(!sql.includes('COALESCE(CAST(uint_big AS CHAR)'));
  const sql8 = snapshotSql('players', OLD8);
  assert.ok(sql8.includes("'~N~', '~N~', '~N~'"));
});

test('snapshot: players_s1 uses its own single-identity complement, not players 428-row complement', () => {
  const sql = snapshotSql('players_s1', FULL11);
  assert.ok(sql.includes("WHERE NOT ((id = 1 AND game_key <=> 'alpha' AND server_id <=> 's1'))"));
  assert.ok(!sql.includes('BETWEEN 1001'));
  assert.ok(!sql.includes("game_key <=> 'beta'"));
});

test('write SQL: explicit eleven columns, no SELECT *; backfills scoped to fixture identity', () => {
  for (const sql of [copyS1Sql(), insertP2RowsSql()]) {
    assert.ok(!/SELECT \*/.test(sql));
    assert.ok(SNAPSHOT_COLUMNS.every((c) => sql.includes(c)));
  }
  for (const sql of backfillPlayersSql()) {
    assert.ok(!/SELECT \*/.test(sql));
    assert.ok(sql.includes('IS NULL'));
    assert.ok(sql.includes('BETWEEN 1001 AND 1425'));
  }
});

test('write SQL: s1 copy limited to id=1 AND alpha/s1; p2 rows use WITH RECURSIVE with decimal literals', () => {
  const copy = copyS1Sql();
  assert.ok(copy.includes("WHERE id = 1 AND game_key = 'alpha' AND server_id = 's1'"));
  const p2 = insertP2RowsSql();
  assert.ok(p2.includes('WITH RECURSIVE'));
  assert.ok(p2.includes('0.100000, 18446744073709551615, 9007199254740993'));
  assert.ok(p2.includes('v*0.25'));
});

test('write SQL: no literal undefined leaks into any generated statement', () => {
  const plans = [
    writePlan(stateWith(false, false)),
    writePlan(stateWith(true, true, OLD8, OLD8)),
    writePlan(stateWith(true, true, FULL11, FULL11)),
    writePlan(stateWith(true, false, OLD8, OLD8)),
    writePlan(stateWith(false, true, OLD8, OLD8)),
  ];
  for (const step of plans.flatMap((p) => p))
    for (const sql of step.sqls)
      assert.ok(!sql.includes('undefined'), `${step.stage} leaked undefined: ${sql.slice(0, 80)}`);
  for (const sql of [
    anchorSql(),
    fixtureAggregateSql(),
    snapshotSql('players', OLD8),
    snapshotSql('players_s1', FULL11),
  ])
    assert.ok(!sql.includes('undefined'), `read SQL leaked undefined: ${sql.slice(0, 80)}`);
});

// —— 写入计划分支 ————————————————————————————————————

const stateWith = (existsPlayers, existsS1, columnsPlayers = OLD8, columnsS1 = OLD8) => ({
  exists: { players: existsPlayers, players_s1: existsS1 },
  layout: {
    players: existsPlayers ? Object.fromEntries(columnsPlayers.map((c) => [c, {}])) : {},
    players_s1: existsS1 ? Object.fromEntries(columnsS1.map((c) => [c, {}])) : {},
  },
  before: {
    players: { n: 0n, digest: 'D', absent: !existsPlayers },
    players_s1: { n: 0n, digest: 'E', absent: !existsS1 },
  },
});

test('plan: both absent -> create players + create s1 like + full stage order', () => {
  const stages = writePlan(stateWith(false, false)).map((s) => s.stage);
  assert.deepEqual(stages, [
    'create-players',
    'insert-base-rows',
    'create-s1',
    'copy-s1',
    'insert-p2-rows',
    'backfill-players',
    'backfill-s1',
  ]);
});

test('plan: old-8 players + absent s1 -> add three columns then create s1', () => {
  const steps = writePlan(stateWith(true, false));
  const addIndex = steps.findIndex((s) => s.stage === 'add-players-columns');
  assert.equal(steps[0].stage, 'add-players-columns');
  assert.equal(steps[addIndex].sqls.length, 3);
  assert.deepEqual(
    steps[addIndex].sqls.map((s) => s.match(/ADD COLUMN (\w+)/)[1]),
    ['amount_dec', 'uint_big', 'big_signed'],
  );
  assert.ok(steps.some((s) => s.stage === 'create-s1'));
  assert.ok(!steps.some((s) => s.stage === 'create-players'));
});

test('plan: only s1 exists -> create players, upgrade s1; both complete -> no DDL stages', () => {
  const onlyS1 = writePlan(stateWith(false, true)).map((s) => s.stage);
  assert.ok(onlyS1.includes('create-players') && onlyS1.includes('add-s1-columns'));
  const complete = writePlan(stateWith(true, true, FULL11, FULL11)).map((s) => s.stage);
  assert.deepEqual(complete, ['insert-base-rows', 'copy-s1', 'insert-p2-rows', 'backfill-players', 'backfill-s1']);
});

// —— 预检门禁（注入 query）———————————————————————————

const makeQuery = (state) => {
  const calls = [];
  const query = async (sql) => {
    calls.push(sql);
    if (sql.includes('information_schema.tables'))
      return [{ n: state.exists[sql.includes("'players_s1'") ? 'players_s1' : 'players'] ? '1' : '0' }];
    if (sql.includes('information_schema.columns') && sql.includes('column_type <>')) return state.typeBad ?? [];
    if (sql.includes('information_schema.columns'))
      return (state.layout[sql.includes("'players_s1'") ? 'players_s1' : 'players'] ?? []).map((c) => ({
        column_name: c,
        data_type: 'x',
        column_type: 'x',
      }));
    if (sql.includes('SELECT id, game_key, server_id FROM'))
      return state.identityRows?.[sql.includes('players_s1') ? 'players_s1' : 'players'] ?? [];
    if (sql.includes('AS digest')) return [{ n: String(state.snapshotN ?? 0), digest: state.snapshotDigest ?? '0' }];
    throw new Error(`unexpected sql: ${sql.slice(0, 60)}`);
  };
  query.calls = calls;
  return query;
};

test('precheck: old-8 layout passes, snapshot read, queries are read-only and precede writes', async () => {
  const query = makeQuery({
    exists: { players: true, players_s1: true },
    layout: { players: OLD8, players_s1: OLD8 },
  });
  const pre = await precheck(query, 'game');
  assert.equal(pre.exists.players, true);
  assert.ok(query.calls.every((sql) => /^SELECT/.test(sql.trim())));
  assert.ok(query.calls.some((sql) => sql.includes('AS digest')));
});

test('precheck: bad new-column type rejected with zero writes', async () => {
  const query = makeQuery({
    exists: { players: true, players_s1: true },
    layout: { players: [...OLD8, 'amount_dec'], players_s1: OLD8 },
    typeBad: [{ column_name: 'amount_dec', data_type: 'double', column_type: 'double' }],
  });
  await assert.rejects(() => precheck(query, 'game'), PrecheckError);
});

test('precheck: missing base column rejected, no base column ADD exists in plan', async () => {
  const query = makeQuery({
    exists: { players: true, players_s1: true },
    layout: { players: OLD8.filter((c) => c !== 'channel'), players_s1: OLD8 },
  });
  await assert.rejects(() => precheck(query, 'game'), /missing base columns/);
  const steps = writePlan(
    stateWith(
      true,
      true,
      OLD8.filter((c) => c !== 'channel'),
      OLD8,
    ),
  );
  assert.ok(steps.flatMap((s) => s.sqls).every((sql) => !sql.includes('ADD COLUMN channel')));
});

test('precheck: retained id with foreign or NULL identity rejected', async () => {
  for (const row of [
    { id: '2', game_key: 'other', server_id: 's2' },
    { id: '1001', game_key: null, server_id: 'p2' },
  ]) {
    const query = makeQuery({
      exists: { players: true, players_s1: true },
      layout: { players: FULL11, players_s1: FULL11 },
      identityRows: { players: [row], players_s1: [] },
    });
    await assert.rejects(() => precheck(query, 'game'), PrecheckError);
  }
});

test('precheck: unparsable counts and existence != 0/1 are failures, not empty/0', async () => {
  const passing = () =>
    makeQuery({ exists: { players: true, players_s1: true }, layout: { players: FULL11, players_s1: FULL11 } });
  const override = (match, respond) => {
    const base = passing();
    return async (sql) => (match(sql) ? respond : base(sql));
  };
  // 存在性返回两行 → 拒绝
  await assert.rejects(
    () =>
      precheck(
        override((s) => s.includes('information_schema.tables'), [{ n: '1' }, { n: '1' }]),
        'game',
      ),
    PrecheckError,
  );
  // 存在性计数为 2（非 0/1）→ 拒绝
  await assert.rejects(
    () =>
      precheck(
        override((s) => s.includes('information_schema.tables'), [{ n: '2' }]),
        'game',
      ),
    /0\/1/,
  );
  // 摘要查询返回零行（解析失败）→ 拒绝，不得当作空表/0
  await assert.rejects(
    () =>
      precheck(
        override((s) => s.includes('AS digest'), []),
        'game',
      ),
    PrecheckError,
  );
  // 计数非纯数字 → 拒绝
  await assert.rejects(
    () =>
      precheck(
        override((s) => s.includes('AS digest'), [{ n: '1.5', digest: '0' }]),
        'game',
      ),
    PrecheckError,
  );
});

test('precheck: empty old-8 table still gets a parseable snapshot projection', async () => {
  const query = makeQuery({
    exists: { players: true, players_s1: true },
    layout: { players: OLD8, players_s1: OLD8 },
    snapshotN: 0,
    snapshotDigest: '0',
  });
  const pre = await precheck(query, 'game');
  assert.equal(pre.before.players.n, 0n);
  assert.ok(query.calls.some((sql) => sql.includes('NULL AS amount_dec')));
});

// —— 执行器统一流程（注入 query/execute 观察次序）———————————

const happyPath = () => {
  const order = [];
  const query = async (sql) => {
    order.push({ kind: 'query', sql });
    if (sql.includes('AS base_bad')) return [{ base_bad: '0', p2_bad: '0', s1_bad: '0' }];
    if (sql.includes('AS alpha_sum')) return [{ alpha_sum: '0.300000', beta_sum: '-0.300000', p2_sum: '42.500000' }];
    if (sql.includes('AS digest')) return [{ n: '0', digest: '0' }];
    return makeQuery({ exists: { players: true, players_s1: true }, layout: { players: FULL11, players_s1: FULL11 } })(
      sql,
    );
  };
  const execute = async (sqls) => {
    order.push({ kind: 'execute', sqls });
    return sqls.length;
  };
  return { query, execute, order };
};

test('run: all precheck queries precede first execute; writes counted; ok on clean pass', async () => {
  const { query, execute, order } = happyPath();
  const report = await runMysqlFixture(query, execute, 'game');
  assert.equal(report.ok, true);
  const firstExecute = order.findIndex((e) => e.kind === 'execute');
  assert.ok(order.slice(0, firstExecute).every((e) => e.kind === 'query'));
  assert.ok(report.writes.count > 0);
  assert.equal(report.writes.stages.length, 5); // complete-repeat branch: no DDL stages
});

test('run: anchor failure reports nonzero and stage, no rollback claim', async () => {
  const { query, execute } = happyPath();
  const badAnchor = async (sql) => {
    if (sql.includes('AS base_bad')) return [{ base_bad: '1', p2_bad: '0', s1_bad: '0' }];
    return query(sql);
  };
  const report = await runMysqlFixture(badAnchor, execute, 'game');
  assert.equal(report.ok, false);
  assert.match(report.reason, /anchor: base_bad=1/);
});

test('run: bad original non-NULL values fail anchors even after NULL backfill ran', async () => {
  const { query, execute } = happyPath();
  const badValues = async (sql) => {
    if (sql.includes('AS base_bad')) return [{ base_bad: '1', p2_bad: '0', s1_bad: '0' }];
    if (sql.includes('AS alpha_sum')) return [{ alpha_sum: '9.900000', beta_sum: '-0.300000', p2_sum: '42.500000' }];
    return query(sql);
  };
  const report = await runMysqlFixture(badValues, execute, 'game');
  assert.equal(report.ok, false);
  assert.ok(report.writes.count > 0, 'writes already sent are not rolled back, failure is reported');
});

test('run: aggregate mismatch and non-fixture snapshot change both fail', async () => {
  const base = happyPath();
  const badAgg = async (sql) => {
    if (sql.includes('AS alpha_sum')) return [{ alpha_sum: '0.300001', beta_sum: '-0.300000', p2_sum: '42.500000' }];
    return base.query(sql);
  };
  assert.match((await runMysqlFixture(badAgg, base.execute, 'game')).reason, /aggregate/);

  const changed = happyPath();
  let digestCalls = 0;
  const changedQuery = async (sql) => {
    if (sql.includes('AS digest')) {
      digestCalls += 1;
      // 前 2 次为前置摘要（players/s1），之后为写入后复读 → 复读结果变化
      return [{ n: digestCalls <= 2 ? '0' : '1', digest: digestCalls <= 2 ? '0' : '999' }];
    }
    return changed.query(sql);
  };
  assert.match((await runMysqlFixture(changedQuery, changed.execute, 'game')).reason, /snapshot/);
});

test('run: precheck rejection means zero execute calls for both tables', async () => {
  const executed = [];
  const query = makeQuery({
    exists: { players: true, players_s1: true },
    layout: { players: [...OLD8, 'amount_dec'], players_s1: OLD8 },
    typeBad: [{ column_name: 'amount_dec', data_type: 'double', column_type: 'double' }],
  });
  const execute = async (sqls) => {
    executed.push(sqls);
    return 0;
  };
  const report = await runMysqlFixture(query, execute, 'game');
  assert.equal(report.ok, false);
  assert.match(report.reason, /precheck/);
  assert.equal(report.writes.count, 0);
  assert.equal(executed.length, 0);
});

test('run: transport error surfaces as failure, never success', async () => {
  const query = async () => {
    throw new Error('docker daemon unreachable');
  };
  const report = await runMysqlFixture(query, async () => 0, 'game');
  assert.equal(report.ok, false);
  assert.match(report.reason, /transport: docker daemon unreachable/);
});

// —— 传输层（真实 docker exec 形状与解析反例）—————————————

test('transport: schema identifiers restricted; malformed rejected', () => {
  assert.equal(validateSchemaName('game'), 'game');
  assert.equal(validateSchemaName('h04_fx_s01'), 'h04_fx_s01');
  for (const bad of ['Game', 'game;x', 'gmweb platform', '', 'a'.repeat(65), '1abc'])
    assert.throws(() => validateSchemaName(bad));
});

test('transport: batch rows parsed with header, NULL literal to null, shape errors rejected', () => {
  const run = (command, args) => {
    assert.equal(command, 'docker');
    assert.equal(args[0], 'exec');
    assert.ok(!JSON.stringify(args).includes('MYSQL_PWD'));
    return { status: 0, stdout: 'id\tgame_key\n1\talpha\n2\tNULL\n', stderr: '' };
  };
  const transport = createMysqlTransport({ container: 'c1', schema: 'game', run });
  const rows = transport.query('SELECT ...');
  assert.deepEqual(rows, [
    { id: '1', game_key: 'alpha' },
    { id: '2', game_key: null },
  ]);

  const badField = createMysqlTransport({
    container: 'c1',
    schema: 'game',
    run: () => ({ status: 0, stdout: 'id\tgame_key\n1\n', stderr: '' }),
  });
  assert.throws(() => badField.query('SELECT ...'), /fields/);

  const empty = createMysqlTransport({
    container: 'c1',
    schema: 'game',
    run: () => ({ status: 0, stdout: '', stderr: '' }),
  });
  // mysql --batch 对零行结果输出为空：解析为 []，行数不足由执行器层拒绝
  assert.deepEqual(empty.query('SELECT ...'), []);
});

test('transport: nonzero exit, timeout, and malformed affected output are errors', () => {
  const fail = createMysqlTransport({
    container: 'c1',
    schema: 'game',
    run: () => ({ status: 1, stdout: '', stderr: 'ERROR 1050 (42S01) at line 1: Table exists' }),
  });
  assert.throws(() => fail.query('SELECT ...'), /mysql exit 1/);

  const timedOut = createMysqlTransport({
    container: 'c1',
    schema: 'game',
    run: () => ({ status: null, stdout: '', stderr: '', timedOut: true }),
  });
  assert.throws(() => timedOut.execute(['SELECT 1;']), /timed out/);

  const run = (command, args, input) => {
    assert.ok(input.includes('SELECT ROW_COUNT() AS affected;'));
    assert.ok(input.includes('<<' + "'GMFIX'"));
    return { status: 0, stdout: 'AFFECTED\n3\nAFFECTED\n0\n', stderr: '' };
  };
  const transport = createMysqlTransport({ container: 'c1', schema: 'game', run });
  assert.equal(transport.execute(['A;', 'B;']), 3);

  // ROW_COUNT 结果数量与语句数不符 → 错误
  const mismatch = createMysqlTransport({
    container: 'c1',
    schema: 'game',
    run: () => ({ status: 0, stdout: 'AFFECTED\n3\n', stderr: '' }),
  });
  assert.throws(() => mismatch.execute(['A;', 'B;']), /expected 2 ROW_COUNT/);

  // 非数字 ROW_COUNT 输出 → 错误
  const garbage = createMysqlTransport({
    container: 'c1',
    schema: 'game',
    run: () => ({ status: 0, stdout: 'AFFECTED\nx\n', stderr: '' }),
  });
  assert.throws(() => garbage.execute(['A;']), /unparsable ROW_COUNT/);
});

// —— 旧入口静态反证（接线后缺口关闭）—————————————————

test('static: old mysqlFixture SQL removed from fixtures.mjs; no SELECT * copy anywhere', () => {
  const fixtures = fs.readFileSync(new URL('./fixtures.mjs', import.meta.url), 'utf8');
  assert.ok(!fixtures.includes('export const mysqlFixture'), 'old eight-column SQL export must not remain');
  const localEnv = fs.readFileSync(new URL('./local-environment.mjs', import.meta.url), 'utf8');
  assert.ok(!/SELECT \* FROM players/.test(localEnv));
  assert.ok(!localEnv.includes('mysqlFixture'));
  // 新接线必须调用同一真实执行路径
  assert.ok(localEnv.includes('mysql-fixture-run.mjs') || localEnv.includes('runMysqlFixture'));
});
