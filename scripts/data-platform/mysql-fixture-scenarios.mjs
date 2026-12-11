// One MySQL-only group; absolute 5 minute deadline and separate bounded cleanup.
import { pathToFileURL } from 'node:url';
import { createMysqlTransport } from './mysql-fixture-transport.mjs';
import { runMysqlFixture } from './mysql-fixture-run.mjs';
import { adminSql } from './mysql-fixture-env.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { createResourceOwner, newRunId, scenarioSchema } from './mysql-fixture-resources.mjs';
import { scenarios } from './mysql-fixture-scenario-cases.mjs';
import {
  assertLayout,
  assertAnchors,
  assertScenarioSamples,
  captureTables,
} from './mysql-fixture-scenario-assertions.mjs';
import { runResourceChecks, runCredentialChecks } from './mysql-fixture-scenario-environment.mjs';

function checkReport(scenario, report, executeCalls, iteration) {
  if (scenario.expect === 'ok') {
    if (!report.ok) throw new Error(report.reason);
    if (iteration > 0 && report.writes.count !== 0) throw new Error('repeat was not idempotent');
  } else {
    const stage = { rejected: 'precheck', 'anchor-failed': 'anchor', 'snapshot-failed': 'snapshot' }[scenario.expect];
    if (report.ok || !report.reason?.startsWith(stage))
      throw new Error(`expected ${stage} rejection, received ${report.reason ?? 'success'}`);
    if (scenario.expect === 'rejected' && executeCalls !== 0) throw new Error('rejected precheck sent fixture writes');
  }
}

async function exerciseScenario(scenario, context, record, transport) {
  const { container, budget } = context;
  if (scenario.seed) adminSql(container, `USE ${record.schema}; ${scenario.seed}`, 'scenario-seed', { budget });
  record.preparationMs = budget.now() - record.started;
  const before = scenario.expect === 'rejected' ? captureTables(transport) : null;
  const fixtureStart = budget.now();
  for (let i = 0; i < (scenario.repeat ?? 1); i++) {
    let executeCalls = 0;
    const execute = (sqls) => {
      executeCalls++;
      const affected = transport.execute(sqls);
      if (scenario.inject && sqls.some((sql) => sql.startsWith('UPDATE players_s1 SET big_signed'))) {
        transport.execute([`UPDATE ${scenario.inject} SET ${scenario.injectColumn ?? 'amount_dec'}=9 WHERE id=7;`]);
        record.faultInjected = true;
      }
      return affected;
    };
    const report = await runMysqlFixture(transport.query, execute, record.schema, { budget });
    record.runs.push({ iteration: i + 1, exitCode: report.ok ? 0 : 1, executeCalls, report });
    checkReport(scenario, report, executeCalls, i);
  }
  record.fixtureMs = budget.now() - fixtureStart;
  if (before) {
    if (JSON.stringify(before) !== JSON.stringify(captureTables(transport)))
      throw new Error('tables or existing samples changed after rejection');
    record.checks.push('both-layouts-and-all-existing-samples-unchanged', 'zero-fixture-writes');
  }
  if (scenario.expect === 'ok') {
    await assertLayout(transport);
    await assertAnchors(transport);
    record.checks.push('layout+anchors+aggregates');
  }
  await assertScenarioSamples(scenario, transport, record);
  budget.check('scenario-acceptance');
}

export async function runScenario(scenario, context) {
  const { container, budget, owner, runId, transportFactory = createMysqlTransport } = context;
  const schema = scenarioSchema(runId, scenario.name);
  const record = { name: scenario.name, schema, started: budget.now(), status: 'FAIL', checks: [], runs: [] };
  try {
    budget.check('scenario-entry');
    owner.acquireSchema(schema);
    const transport = transportFactory({ container, schema, budget });
    await exerciseScenario(scenario, context, record, transport);
    budget.check('scenario-complete');
    record.status = 'PASS';
  } catch (error) {
    record.reason = error.message;
  } finally {
    record.cleanup = owner.release(schema);
    // FAILED = provably not executed; UNKNOWN = dispatched without confirmation. Both keep the
    // resource identity and both must fail the scenario (UNKNOWN additionally blocks any
    // automatic retry of that name in later runs).
    if (record.cleanup.status === 'FAILED' || record.cleanup.status === 'UNKNOWN') record.status = 'FAIL';
  }
  record.ms = budget.now() - record.started;
  return record;
}

export async function runScenarioGroup({ container, only, budget = createDeadline(), log = console.log }) {
  const runId = newRunId();
  const owner = createResourceOwner({ container, budget });
  const context = { container, budget, owner, runId };
  const selected = scenarios.filter((s) => !only || s.name.split('-')[0] === only);
  if (only && selected.length === 0) throw new Error('unknown scenario selector');
  const results = [];
  for (const scenario of selected) {
    let record;
    try {
      budget.check('group-next-scenario');
    } catch {
      record = { name: scenario.name, status: 'SKIPPED', reason: 'absolute deadline exceeded' };
    }
    record ??= await runScenario(scenario, context);
    results.push(record);
    log(JSON.stringify(record));
  }
  if (!only) {
    for (const check of [runResourceChecks, runCredentialChecks]) {
      const record = await check(context);
      results.push(record);
      log(JSON.stringify(record));
    }
  }
  let deadlineFailed = false;
  try {
    budget.check('group-complete');
  } catch {
    deadlineFailed = true;
  }
  const resources = owner.report();
  let cleanupVerified = false;
  try {
    const names = [...resources.cleanup.map((r) => r.name), `h04_fx_${runId}q`];
    const literals = names.map((name) => `'${name}'`).join(',');
    const result = adminSql(
      container,
      `SELECT
      (SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name IN (${literals})) +
      (SELECT COUNT(*) FROM mysql.user WHERE User IN (${literals})) AS remaining;`,
      'verify-owned-absence',
      { budget },
    );
    cleanupVerified = result.stdout.trim() === 'remaining\n0';
  } catch {
    cleanupVerified = false;
  }
  const failed = results.filter((r) => r.status !== 'PASS').length;
  const summary = {
    runId,
    total: results.length,
    failed,
    deadlineFailed,
    cleanupVerified,
    resources,
    exitCode:
      failed || deadlineFailed || !cleanupVerified || resources.retained.length || resources.uncertain.length ? 1 : 0,
  };
  log(JSON.stringify(summary));
  return summary;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const args = process.argv.slice(2);
  const option = (name) => args[args.indexOf(`--${name}`) + 1];
  if (!args.includes('--container')) throw new Error('explicit --container required');
  const summary = await runScenarioGroup({
    container: option('container'),
    only: args.includes('--only') ? option('only') : null,
  });
  process.exitCode = summary.exitCode;
}
