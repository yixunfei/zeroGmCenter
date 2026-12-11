import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { runMysqlFixture } from './mysql-fixture-run.mjs';
import { precheck } from './mysql-fixture-precheck.mjs';
import { BASE_COLUMNS, SNAPSHOT_COLUMNS } from './mysql-fixture-constants.mjs';
import { createMysqlTransport, validateSchemaName } from './mysql-fixture-transport.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { createResourceOwner, newRunId, scenarioSchema } from './mysql-fixture-resources.mjs';
import { adminSql, adminShell, mysqlEnvPrepSql, createScenarioSchemaSql } from './mysql-fixture-env.mjs';
import { parseSnapshot } from './mysql-fixture-snapshot.mjs';
import { runScenario, runScenarioGroup } from './mysql-fixture-scenarios.mjs';

// Scripted result transport: observes actual production SQL and control flow, no data model.
function responses(columns = SNAPSHOT_COLUMNS) {
  const calls = [];
  const query = async (sql) => {
    calls.push({ kind: 'query', sql });
    if (sql.includes('information_schema.tables')) return [{ n: '1' }];
    if (sql.includes('information_schema.columns') && sql.includes('column_type <>')) return [];
    if (sql.includes('information_schema.columns'))
      return columns.map((column_name) => ({ column_name, data_type: 'x', column_type: 'x' }));
    if (sql.includes('SELECT id, game_key, server_id FROM')) return [];
    if (sql.includes('AS digest')) return [{ n: '9007199254740993123', digest: '1234567890123456789012345' }];
    if (sql.includes('AS base_bad')) return [{ base_bad: '0', p2_bad: '0', s1_bad: '0' }];
    if (sql.includes('AS alpha_sum')) return [{ alpha_sum: '0.300000', beta_sum: '-0.300000', p2_sum: '42.500000' }];
    throw new Error('unexpected query');
  };
  return {
    query,
    calls,
    execute: async (sqls) => {
      calls.push({ kind: 'execute', sqls });
      return 0;
    },
  };
}

test('SCHEMA: all reusable entry gates reject unauthorized targets before any call', async () => {
  for (const schema of [
    'gmweb',
    'mysql',
    'information_schema',
    'performance_schema',
    'sys',
    'orders',
    'Game',
    'game;x',
    '',
    'a'.repeat(65),
  ]) {
    let calls = 0;
    const query = () => {
      calls++;
      throw new Error('should not call');
    };
    assert.throws(() => createMysqlTransport({ container: 'stub', schema, run: query }));
    assert.equal((await runMysqlFixture(query, query, schema)).ok, false);
    await assert.rejects(() => precheck(query, schema));
    assert.equal(calls, 0);
  }
  for (const schema of ['game', scenarioSchema(newRunId(), 's01')]) assert.equal(validateSchemaName(schema), schema);
  const cli = spawnSync(
    process.execPath,
    ['scripts/data-platform/mysql-fixture-cli.mjs', '--container', 'never-used', '--schema', 'gmweb'],
    { encoding: 'utf8', timeout: 3000 },
  );
  assert.notEqual(cli.status, 0);
  assert.match(cli.stderr, /not an authorized/);
});

test('SNAPSHOT A: both tables use old/partial projection before and all eleven after', async () => {
  for (const columns of [BASE_COLUMNS, [...BASE_COLUMNS, 'amount_dec'], SNAPSHOT_COLUMNS]) {
    const io = responses(columns);
    assert.equal((await runMysqlFixture(io.query, io.execute, 'game')).ok, true);
    const sqls = io.calls.filter((c) => c.sql?.includes('AS digest')).map((c) => c.sql);
    assert.equal(sqls.length, 4);
    for (const sql of sqls.slice(2))
      for (const column of SNAPSHOT_COLUMNS) {
        assert.ok(sql.includes(`${column} AS ${column}`));
        assert.ok(!sql.includes(`NULL AS ${column}`));
      }
    for (const sql of sqls.slice(0, 2))
      for (const column of SNAPSHOT_COLUMNS.filter((c) => !columns.includes(c)))
        assert.ok(sql.includes(`NULL AS ${column}`));
  }
});

test('SNAPSHOT B: strict shared parse rejects invalid shapes and integers at both read phases', async () => {
  const invalid = [
    [],
    null,
    [null],
    [{}],
    [{ n: '0' }],
    [{ n: '0', digest: 'not-a-number' }],
    [{ n: '0', digest: '-1' }],
    [{ n: '1e2', digest: '0' }],
    [{ n: '0', digest: 0 }],
    [{ n: '0', digest: '1.0' }],
    [{ n: '0', digest: '0', extra: 'bad' }],
  ];
  for (const bad of invalid)
    for (const phase of ['before', 'after']) {
      const io = responses();
      let snapshots = 0;
      const query = (sql) => {
        if (sql.includes('AS digest') && (++snapshots <= 2 ? phase === 'before' : phase === 'after')) return bad;
        return io.query(sql);
      };
      const report = await runMysqlFixture(query, io.execute, 'game');
      assert.equal(report.ok, false);
      assert.match(report.reason, /snapshot/);
      assert.equal(
        io.calls.some((c) => c.kind === 'execute'),
        phase === 'after',
      );
    }
  const huge = '900719925474099312345678901';
  assert.deepEqual(
    parseSnapshot([{ n: huge, digest: huge }], (s) => new Error(s)),
    { n: BigInt(huge), digest: huge },
  );
  const io = responses();
  let reads = 0;
  const query = (sql) =>
    sql.includes('AS digest')
      ? [{ n: huge, digest: ++reads <= 2 ? huge : '900719925474099312345678902' }]
      : io.query(sql);
  assert.match((await runMysqlFixture(query, io.execute, 'game')).reason, /snapshot/);
});

test('BUDGET: expiry at entry, during precheck, between writes, and final read cannot pass', async () => {
  for (const phase of ['entry', 'precheck', 'write', 'final']) {
    let time = 0;
    const budget = createDeadline({ durationMs: 10, now: () => time });
    const io = responses();
    let snapshots = 0;
    if (phase === 'entry') time = 11;
    const query = async (sql) => {
      const result = await io.query(sql);
      if (phase === 'precheck' || (phase === 'final' && sql.includes('AS digest') && ++snapshots === 4)) time = 11;
      return result;
    };
    const execute = async (sqls) => {
      const result = await io.execute(sqls);
      if (phase === 'write') time = 11;
      return result;
    };
    const report = await runMysqlFixture(query, execute, 'game', { budget });
    assert.equal(report.ok, false);
    assert.match(report.reason, /deadline/);
    assert.equal(
      io.calls.filter((c) => c.kind === 'execute').length,
      phase === 'write' ? 1 : phase === 'final' ? 5 : 0,
    );
  }
  const io = responses();
  assert.equal(
    (await runMysqlFixture(io.query, io.execute, 'game', { budget: createDeadline({ durationMs: 100 }) })).ok,
    true,
  );
});

test('BUDGET: real transport/admin pass min timeout and do not launch past deadline', () => {
  let time = 0;
  const budget = createDeadline({ durationMs: 50, now: () => time });
  const observed = [];
  const run = (_c, _a, _input, options) => {
    observed.push(options.timeout);
    return { status: 0, stdout: 'n\n0\n' };
  };
  const t = createMysqlTransport({ container: 'stub', schema: 'game', budget, run });
  t.schemaExists();
  time = 45;
  adminSql('stub', 'SELECT 1;', 'prep', { budget, run });
  assert.deepEqual(observed, [50, 5]);
  time = 50;
  assert.throws(() => t.execute(['CREATE TABLE x(id INT);']), /deadline/);
  assert.throws(() => adminSql('stub', 'SELECT 1;', 'prep', { budget, run }), /deadline/);
  assert.equal(observed.length, 2);
});

test('RESOURCE: collision never acquired; own failure cleanup bounded; cleanup failure retained', async () => {
  let time = 0;
  const budget = createDeadline({ durationMs: 20, now: () => time });
  const calls = [];
  const admin = (_c, _sql, label, { budget: b, onSuccess }) => {
    calls.push({ label, timeout: b.timeout(120000, label) });
    if (label.includes('collision')) throw new Error('exists');
    onSuccess?.();
    b.check(label);
  };
  const owner = createResourceOwner({ container: 'stub', budget, admin });
  assert.throws(() => owner.acquireSchema('h04_fx_collision'), /exists/);
  assert.equal(owner.release('h04_fx_collision').status, 'NOT_OWNED');
  owner.acquireSchema('h04_fx_owned');
  time = 21;
  assert.equal(owner.release('h04_fx_owned').status, 'CLEANED');
  assert.equal(calls.at(-1).timeout, 10000);
  assert.equal(owner.report().retained.length, 0);
  const failed = createResourceOwner({
    container: 'stub',
    budget: createDeadline(),
    admin: (_c, _s, label, o) => {
      if (label.startsWith('cleanup')) throw new Error('cleanup unavailable');
      o.onSuccess();
    },
  });
  failed.acquireSchema('h04_fx_owned');
  assert.equal(failed.release('h04_fx_owned').status, 'FAILED');
  assert.deepEqual(failed.report().retained, ['h04_fx_owned']);
  assert.ok(!createScenarioSchemaSql('h04_fx_collision').includes('IF NOT EXISTS'));
  assert.notEqual(scenarioSchema(newRunId(), 's01'), scenarioSchema(newRunId(), 's01'));
});

test('RESOURCE/BUDGET: create success crossing deadline is registered and exactly cleaned', () => {
  let time = 0;
  const budget = createDeadline({ durationMs: 10, now: () => time });
  const calls = [];
  const owner = createResourceOwner({
    container: 'stub',
    budget,
    admin: (c, s, l, o) =>
      adminSql(c, s, l, {
        ...o,
        run: (_c, _a, _i, opts) => {
          calls.push(opts.timeout);
          time += 11;
          return { status: 0, stdout: '' };
        },
      }),
  });
  assert.throws(() => owner.acquireSchema('h04_fx_late'), /deadline/);
  assert.deepEqual(owner.report().retained, ['h04_fx_late']);
  assert.equal(owner.release('h04_fx_late').status, 'CLEANED');
  assert.deepEqual(calls, [10, 10000]);
});

test('BUDGET: expired scenario/group records not executed and fails without database calls', async () => {
  let time = 0;
  const budget = createDeadline({ durationMs: 1, now: () => time });
  time = 2;
  let acquired = 0;
  const record = await runScenario(
    { name: 's01', expect: 'ok' },
    {
      budget,
      runId: 'unit',
      container: 'stub',
      owner: { acquireSchema: () => acquired++, release: () => ({ status: 'NOT_OWNED' }) },
    },
  );
  assert.equal(record.status, 'FAIL');
  assert.equal(acquired, 0);
  const group = await runScenarioGroup({ container: 'stub', only: 's01', budget, log: () => {} });
  assert.equal(group.exitCode, 1);
  assert.equal(group.deadlineFailed, true);
});

test('CREDENTIAL: secret injection is stdin-only hex and failures suppress raw database output', () => {
  const shell = adminShell(mysqlEnvPrepSql());
  assert.ok(shell.includes('od -An -v -tx1'));
  assert.ok(shell.includes('QUOTE(@fixture_secret)'));
  assert.ok(!shell.includes('reader-pw-placeholder'));
  assert.ok(shell.includes('CREATE USER IF NOT EXISTS'));
  assert.ok(!shell.includes('ALTER USER'));
  let args;
  assert.throws(
    () =>
      adminSql('stub', mysqlEnvPrepSql(), 'prep', {
        run: (_c, a) => {
          args = a;
          return { status: 1, stderr: 'secret-and-full-sql-must-not-escape' };
        },
      }),
    (e) => e.message === 'prep: exit 1; database output suppressed',
  );
  assert.deepEqual(args, ['exec', '-i', 'stub', 'sh']);
});
