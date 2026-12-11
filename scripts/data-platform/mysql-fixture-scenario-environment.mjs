import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { adminSql, readerAccountSql, runProcess } from './mysql-fixture-env.mjs';
import { createResourceOwner, scenarioSchema } from './mysql-fixture-resources.mjs';
import { createMysqlTransport } from './mysql-fixture-transport.mjs';
import { runScenario } from './mysql-fixture-scenarios.mjs';

export async function runResourceChecks(context) {
  const { owner, container, budget, runId } = context;
  const start = budget.now();
  const schema = scenarioSchema(runId, 's90');
  const record = { name: 'resource-collision-and-own-seed-failure', status: 'FAIL' };
  try {
    budget.check('resource-check-entry');
    owner.acquireSchema(schema);
    adminSql(container, `USE ${schema}; CREATE TABLE marker (id INT); INSERT INTO marker VALUES (73);`, 'marker-seed', {
      budget,
    });
    const transport = createMysqlTransport({ container, schema, budget });
    record.version = transport.query('SELECT VERSION() AS version;')[0].version;
    assert.match(record.version, /^8\.4\./);
    const calls = [];
    const contender = createResourceOwner({
      container,
      budget,
      admin: (...args) => {
        calls.push(args[2]);
        return adminSql(...args);
      },
    });
    let fixtureCalls = 0;
    const rejected = await runScenario(
      { name: 's90-collision', seed: 'INVALID', expect: 'ok' },
      {
        ...context,
        owner: contender,
        transportFactory: () => {
          fixtureCalls++;
          throw new Error('must not run');
        },
      },
    );
    assert.equal(rejected.status, 'FAIL');
    assert.equal(rejected.cleanup.status, 'NOT_OWNED');
    assert.equal(calls.length, 1);
    assert.equal(fixtureCalls, 0);
    assert.deepEqual(transport.query('SELECT id FROM marker;'), [{ id: '73' }]);
    record.collision = {
      refused: true,
      acquireCalls: 1,
      seedCalls: 0,
      fixtureCalls,
      dropCalls: 0,
      markerUnchanged: true,
    };
    const failed = await runScenario({ name: 's91-own-seed-failure', seed: 'INVALID SQL;', expect: 'ok' }, context);
    assert.equal(failed.status, 'FAIL');
    assert.equal(failed.cleanup.status, 'CLEANED');
    assert.equal(createMysqlTransport({ container, schema: failed.schema, budget }).schemaExists(), false);
    record.seedFailure = { refused: true, ownCleanup: failed.cleanup, absenceVerified: true };
    budget.check('resource-check-complete');
    record.status = 'PASS';
  } catch (error) {
    record.reason = error.message;
  } finally {
    record.cleanup = owner.release(schema);
    if (record.cleanup.status === 'FAILED' || record.cleanup.status === 'UNKNOWN') record.status = 'FAIL';
  }
  record.ms = budget.now() - start;
  return record;
}

function secretOverrideRun(secretHex) {
  return (command, args, input, options) =>
    runProcess(command, args, `od() { printf '%s' '${secretHex}'; }\n${input}`, options);
}

function login({ container, budget }, user, { wrong = false, value } = {}) {
  const source =
    value === undefined
      ? 'cat /run/secrets/mysql_reader'
      : `printf '${[...Buffer.from(value)].map((v) => '\\' + v.toString(8).padStart(3, '0')).join('')}'`;
  const shell = `set -eu\npassword=$(${source})\nexport MYSQL_PWD="\${password}${wrong ? '_mismatch' : ''}"\nmysql --protocol=TCP -h 127.0.0.1 -u ${user} --batch --skip-column-names -e 'SELECT 1;'`;
  const result = runProcess('docker', ['exec', '-i', container, 'sh'], shell, {
    timeout: budget.timeout(10000, 'reader-login'),
  });
  budget.check('reader-login');
  if (result.timedOut) throw new Error('reader login timeout');
  if (wrong) {
    if (result.status === 0 || !/ERROR 1045/.test(result.stderr))
      throw new Error('wrong credential did not produce access denied');
  } else if (result.status !== 0 || result.stdout.trim() !== '1') throw new Error('matching reader credential failed');
  return { exitCode: result.status, expectedAccess: !wrong };
}

export async function runCredentialChecks(context) {
  const { container, budget, owner, runId } = context;
  const start = budget.now();
  const schema = scenarioSchema(runId, 's92');
  const user = 'h04_fx_' + runId;
  const quoteUser = user + 'q';
  const record = { name: 'reader-secret-new-existing-quoted', status: 'FAIL' };
  // The ephemeral quote-bearing secret is kept only in memory and stdin, never reported.
  const special = randomBytes(24).toString('hex') + '\'\\"$;\nZ';
  const injectedRun = secretOverrideRun(Buffer.from(special).toString('hex'));
  const quoteOwner = createResourceOwner({
    container,
    budget,
    cleanupMs: 10000,
    admin: (c, sql, label, options) => adminSql(c, sql, label, { ...options, run: injectedRun }),
  });
  try {
    budget.check('credential-entry');
    owner.acquireSchema(schema);
    owner.acquire(user, readerAccountSql({ user, schema, exclusive: true, grant: false }), `DROP USER '${user}'@'%';`);
    record.matching = login(context, user);
    record.mismatch = login(context, user, { wrong: true });
    adminSql(container, readerAccountSql({ user, schema }), 'existing-account-no-reset', { budget, run: injectedRun });
    record.existingAccount = login(context, user);
    quoteOwner.acquire(
      quoteUser,
      readerAccountSql({ user: quoteUser, schema, exclusive: true, grant: false }),
      `DROP USER '${quoteUser}'@'%';`,
    );
    record.quotedSecret = login(context, quoteUser, { value: special });
    record.quotedMismatch = login(context, quoteUser, { value: special, wrong: true });
    budget.check('credential-complete');
    record.status = 'PASS';
  } catch (error) {
    record.reason = error.message;
  } finally {
    record.cleanup = [quoteOwner.release(quoteUser), owner.release(user), owner.release(schema)];
    record.quoteResources = quoteOwner.report();
    if (
      record.cleanup.some((r) => r.status === 'FAILED' || r.status === 'UNKNOWN') ||
      record.quoteResources.uncertain.length
    )
      record.status = 'FAIL';
  }
  record.ms = budget.now() - start;
  return record;
}
