// H04-MYSQL-NUMERIC-READ / R4 — FIXTURE-CLEANUP-01 A1/A2/B/C/D fixed-boundary tests.
// Executes the CURRENT production CLI (h04-mysql-numeric-fixture.mjs) in a VM with the REAL
// adminSql/budget/ownership/resource modules; only the SQL child process, the clock, the
// transport/run and selected rmSync calls are doubled (same pattern as the accepted V05
// review script). Side effects are applied to the controlled "database" BEFORE the clock is
// advanced past a deadline, so timing is real ordering, not an Nth-guard fake. No Docker, no
// credentials, no real database.
import test from 'node:test';
import assert from 'node:assert/strict';
import * as fs from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const fixturePath = join(root, 'scripts/data-platform/h04-mysql-numeric-fixture.mjs');
const source = fs.readFileSync(fixturePath, 'utf8');
const actualResources = await import(pathToFileURL(join(root, 'scripts/data-platform/mysql-fixture-resources.mjs')));
const actualOwnership = await import(
  pathToFileURL(join(root, 'scripts/data-platform/h04-mysql-numeric-ownership.mjs'))
);
const actualEnv = await import(pathToFileURL(join(root, 'scripts/data-platform/mysql-fixture-env.mjs')));
const actualBudget = await import(pathToFileURL(join(root, 'scripts/data-platform/mysql-fixture-budget.mjs')));
const work = fs.mkdtempSync(join(tmpdir(), 'h04-r4-boundary-'));
const originalCwd = process.cwd();
const build = 'target-h04-mysql-numeric-read-d01';
const journalFile = `${build}/h04-mysql-numeric-ownership.json`;
const connectionFile = `${build}/h04-mysql-numeric-connection.json`;
const passwordFile = `${build}/h04-mysql-numeric-reader.password`;
const state = {};
const runIdFor = (n) => n.toString(16).padStart(20, '0');
const schemaFor = (n) => `h04_fx_${runIdFor(n)}num`;
const readerFor = (n) => `h04_fx_${runIdFor(n).slice(0, 12)}num`;

function reset(name) {
  const dir = join(work, name);
  fs.mkdirSync(dir, { recursive: true });
  process.chdir(dir);
  Object.assign(state, {
    clock: 0,
    run: 0,
    db: new Map(),
    calls: [],
    mode: '',
    failDrop: false,
    failSchemaDrop: false,
    failFinalQuery: false,
    blockRm: new Set(),
    blockJournalRm: false,
  });
}

// Controlled database: apply the side effect FIRST, then (for late modes) advance the clock
// past the relevant deadline — the confirmed-then-late ordering is real. state.calls records
// statements that actually REACHED the database: a command that cannot start (R5's retryable
// NOT_STARTED class) is returned before the push, so it never counts as a database call.
function databaseResult(sql, label) {
  const createSchema = sql.match(/^CREATE SCHEMA (\w+);/);
  const createReader = sql.match(/CREATE USER ''(\w+)''/);
  const dropSchema = sql.match(/^DROP SCHEMA (\w+);/);
  const dropReader = sql.match(/^DROP USER IF EXISTS `(\w+)`;/);
  if ((dropSchema || dropReader) && (state.failDrop || (state.failSchemaDrop && dropSchema)))
    return { status: null, timedOut: false, startError: 'ENOENT', stdout: '', stderr: '' };
  state.calls.push({ sql, label });
  if (createSchema || createReader) {
    const name = (createSchema || createReader)[1];
    if (state.db.has(name)) return { status: 1 }; // collision: nothing created
    state.db.set(name, 'this-run');
    if (createSchema && state.mode === 'schema-uncertain') return { status: null, timedOut: true };
    if ((createSchema && state.mode === 'schema-late') || (createReader && state.mode === 'reader-late')) {
      state.clock += 180001; // past the 180s prepare deadline, AFTER the create was confirmed
    }
  } else if (dropSchema || dropReader) {
    const name = (dropSchema || dropReader)[1];
    if (dropSchema && !state.db.has(name)) return { status: 1 };
    state.db.delete(name);
    if (dropReader && state.mode === 'drop-late') state.clock += 10001; // past the 10s per-DROP budget, AFTER the drop was confirmed
  } else assert.match(sql, /^GRANT SELECT,/);
  return { status: 0, timedOut: false };
}

const admin = (container, sql, label, options) =>
  actualEnv.adminSql(container, sql, label, { ...options, run: () => databaseResult(sql, label) });
const virtualDeadline = (options = {}) => actualBudget.createDeadline({ ...options, now: () => state.clock });

async function cli(mode) {
  const output = [];
  const imports = {
    'node:fs': {
      ...fs,
      rmSync: (path, options) => {
        if (state.blockRm.has(path)) throw Object.assign(new Error('controlled unlink denial'), { code: 'EACCES' });
        return fs.rmSync(path, options);
      },
    },
    'node:process': {
      argv: ['node', fixturePath, mode],
      exit: (code) => {
        throw Object.assign(new Error('controlled exit'), { exitCode: code });
      },
    },
    'node:child_process': {
      spawnSync: (_cmd, args) => {
        if (args[0] === 'port') return { status: 0, stdout: '127.0.0.1:3306' };
        if (args[0] === 'exec' && args[2] === 'cat') return { status: 0, stdout: 'synthetic-r4-value' };
        throw new Error('external process forbidden');
      },
    },
    './mysql-fixture-env.mjs': actualEnv,
    './mysql-fixture-budget.mjs': { ...actualBudget, createDeadline: virtualDeadline },
    './mysql-fixture-resources.mjs': {
      ...actualResources,
      newRunId: () => runIdFor(++state.run),
      createResourceOwner: (options) => actualResources.createResourceOwner({ ...options, admin }),
    },
    './h04-mysql-numeric-ownership.mjs': {
      ...actualOwnership,
      createJournalOwner: (options) =>
        actualOwnership.createJournalOwner({ ...options, budget: virtualDeadline({ durationMs: 30000 }), admin }),
      removeJournal: (path) => {
        if (state.blockJournalRm)
          throw Object.assign(new Error('controlled journal unlink denial'), { code: 'EACCES' });
        return actualOwnership.removeJournal(path);
      },
    },
    './mysql-fixture-transport.mjs': {
      createMysqlTransport: () => ({
        execute: async () => {},
        query: async (sql) => {
          if (state.failFinalQuery && sql.includes('players_rows')) throw new Error('controlled final query failure');
          return [{ players_rows: 428, slice_rows: 7 }];
        },
      }),
    },
    './mysql-fixture-run.mjs': { runMysqlFixture: async () => ({ ok: true }) },
  };
  // V06-style same-source injection (no node:vm): this machine's VM worker repeatedly crashed
  // with 0xC0000005 (evidence kept in D05). The CLI source is evaluated verbatim; ONLY its
  // nine import declarations are bound to the dependency table above.
  let linked = 0;
  const program = source
    .replace(/^#![^\n]*\n/, '')
    .replace(/import\s+\{([^}]+)\}\s+from\s+'([^']+)';/g, (_match, names, specifier) => {
      assert.ok(imports[specifier], specifier);
      linked++;
      return 'const {' + names + '} = dependencies[' + JSON.stringify(specifier) + '];';
    });
  assert.equal(linked, 9, 'only the nine import statements may be substituted');
  const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
  const execute = new AsyncFunction('dependencies', 'console', program);
  let code = 0;
  try {
    await execute(imports, { log: (x) => output.push(JSON.parse(x)), error: (x) => output.push(JSON.parse(x)) });
  } catch (error) {
    if (error.exitCode === undefined) throw error;
    code = error.exitCode;
  }
  return { code, output };
}

const readJournal = () => JSON.parse(fs.readFileSync(journalFile, 'utf8'));
const present = () => ({
  journal: fs.existsSync(journalFile),
  connection: fs.existsSync(connectionFile),
  password: fs.existsSync(passwordFile),
});
// The VM exit() stub throws, so after any exit(1) path the CLI's outer catch appends a
// trailing FAILED line with error 'controlled exit' (in a real process exit terminates
// immediately). Skip that artifact when looking up the semantically relevant line.
const statusEntry = (output, status) =>
  output.filter((item) => item.status === status && item.error !== 'controlled exit').at(-1) ??
  output.filter((item) => item.status === status).at(-1);
const sqlCalls = (pattern, calls = state.calls) => calls.filter((c) => pattern.test(c.sql));
const assertNoSecretLeak = (...results) => {
  for (const result of results) assert.equal(JSON.stringify(result.output).includes('synthetic-r4-value'), false);
};

test('R4-A1: uncertain schema CREATE keeps a durable UNCERTAIN candidate; zero DROP; prepare/cleanup blocked', async () => {
  reset('a1');
  state.mode = 'schema-uncertain';
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  const failed = statusEntry(prepare.output, 'FAILED');
  assert.match(failed.error, /timed out/);
  // Durable identity: run/container/kind/name/create result, persisted even though the
  // process died before any later stage. The schema actually exists in the controlled db.
  const journal = readJournal();
  assert.equal(journal.version, 3);
  assert.equal(journal.container, 'gmweb-fixture-mysql');
  assert.equal(typeof journal.runId, 'string');
  assert.deepEqual(
    journal.resources.map((e) => [e.kind, e.name, e.createStatus, e.releaseStatus]),
    [['schema', schemaFor(1), 'UNCERTAIN', 'NONE']],
  );
  assert.equal(state.db.has(schemaFor(1)), true);
  assert.equal(sqlCalls(/^DROP/).length, 0); // unknown outcome is never auto-dropped

  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 1);
  const retained = statusEntry(cleanup.output, 'RETAINED');
  assert.deepEqual(retained.uncertainCandidates, [schemaFor(1)]);
  assert.equal(sqlCalls(/^DROP/).length, 0); // still zero DROP after reload
  assert.equal(present().journal, true); // identity kept

  const callsBefore = state.calls.length;
  const refused = await cli('prepare');
  assert.equal(refused.code, 1);
  assert.ok(statusEntry(refused.output, 'REFUSED')); // never overwritten
  assert.equal(state.calls.length, callsBefore); // zero database calls

  // Manual resolution (a human verifies and drops the orphan by hand, then removes the
  // candidate journal): only then is a new prepare allowed. Never automatic.
  state.mode = '';
  fs.rmSync(journalFile);
  state.db.delete(schemaFor(1));
  assert.equal((await cli('prepare')).code, 0);
  assert.equal((await cli('cleanup')).code, 0);
  assert.equal(state.db.size, 0);
  assertNoSecretLeak(prepare, cleanup, refused);
});

test('R4-A2: confirmed schema CREATE + late deadline + failed DROP keeps EXCLUSIVE PENDING; retry converges', async () => {
  reset('a2');
  state.mode = 'schema-late';
  state.failDrop = true;
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  const failed = statusEntry(prepare.output, 'FAILED');
  assert.match(failed.error, /deadline/);
  // The confirmed create is NOT erased by the post-hoc deadline error: EXCLUSIVE + PENDING
  // with the failed DROP result persisted.
  const entry = readJournal().resources.find((e) => e.kind === 'schema');
  assert.equal(entry.name, schemaFor(1));
  assert.equal(entry.createStatus, 'EXCLUSIVE');
  assert.equal(entry.releaseStatus, 'PENDING');
  assert.match(entry.releaseError, /could not be started/);
  assert.equal(state.db.has(schemaFor(1)), true); // still owned and unreleased
  assert.equal(sqlCalls(/^DROP SCHEMA/).length, 0); // the retryable failure never dispatched a DROP

  state.failDrop = false;
  const callsBefore = state.calls.length;
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 0);
  assert.equal(cleanup.output.at(-1).status, 'CLEANED');
  assert.equal(sqlCalls(/^DROP SCHEMA/, state.calls.slice(callsBefore)).length, 1); // exactly one retry DROP
  assert.equal(state.db.size, 0);
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  assertNoSecretLeak(prepare, cleanup);
});

test('R4-B: confirmed DROP + late deadline persists RELEASED; retry never re-DROPs a foreign same name', async () => {
  reset('b');
  assert.equal((await cli('prepare')).code, 0);
  const reader = readerFor(1);
  const schema = schemaFor(1);
  state.mode = 'drop-late'; // reader DROP confirmed, then its 10s budget check fails
  state.failSchemaDrop = true; // keep the journal on disk so the persisted state is observable
  const first = await cli('cleanup');
  assert.equal(first.code, 1);
  assert.ok(statusEntry(first.output, 'RETAINED'));
  assert.equal(state.db.has(reader), false); // the reader DROP really happened
  const journal = readJournal();
  const readerEntry = journal.resources.find((e) => e.name === reader);
  const schemaEntry = journal.resources.find((e) => e.name === schema);
  assert.equal(readerEntry.releaseStatus, 'RELEASED'); // confirmed side effect wins over the late error
  assert.equal(schemaEntry.releaseStatus, 'PENDING');

  // A foreign account takes the released name; the next round must not touch it.
  state.db.set(reader, 'foreign-replacement');
  state.mode = '';
  state.failSchemaDrop = false;
  const callsBefore = state.calls.length;
  const second = await cli('cleanup');
  assert.equal(second.code, 0);
  const roundTwo = state.calls.slice(callsBefore);
  assert.equal(sqlCalls(/^DROP SCHEMA/, roundTwo).length, 1);
  assert.equal(sqlCalls(/^DROP USER/, roundTwo).length, 0); // zero re-DROP of the released name
  assert.equal(state.db.get(reader), 'foreign-replacement'); // foreign resource untouched
  assert.deepEqual(second.output.at(-1).skippedReleased, [reader]);
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assertNoSecretLeak(first, second);
});

test('R4-B-late: confirmed DROP + late deadline alone converges CLEANED with the late diagnostic', async () => {
  reset('b-late');
  assert.equal((await cli('prepare')).code, 0);
  state.mode = 'drop-late';
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 0);
  const cleaned = cleanup.output.at(-1);
  assert.equal(cleaned.status, 'CLEANED');
  const readerRelease = cleaned.released.find((r) => /^h04_fx_\w{12}num$/.test(r.name));
  assert.equal(readerRelease.status, 'CLEANED');
  assert.match(readerRelease.late, /deadline/); // the late error is reported, not swallowed
  assert.equal(state.db.size, 0);
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  assertNoSecretLeak(cleanup);
});

test('R4-C: confirmed reader CREATE + late deadline is EXCLUSIVE, precisely released, converges', async () => {
  reset('c');
  state.mode = 'reader-late';
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  const failed = statusEntry(prepare.output, 'FAILED');
  assert.match(failed.error, /deadline/);
  // The old defect surfaced as 'cannot mark release of unknown resource'; it must be gone.
  assert.equal(
    prepare.output.some((x) => x.error?.includes('cannot mark release of unknown resource')),
    false,
  );
  // Both confirmed resources were released in the bounded failure path; state fully converged.
  assert.equal(sqlCalls(/^DROP USER IF EXISTS/).length, 1);
  assert.equal(sqlCalls(/^DROP SCHEMA/).length, 1);
  assert.equal(state.db.size, 0);
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  state.mode = '';
  assert.equal((await cli('prepare')).code, 0);
  assert.equal((await cli('cleanup')).code, 0);
  assertNoSecretLeak(prepare);
});

test('R4-C-retained: confirmed reader CREATE + late deadline + failed reader DROP keeps EXCLUSIVE PENDING', async () => {
  reset('c-retained');
  state.mode = 'reader-late';
  state.failDrop = true;
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  // The confirmed reader is persisted EXCLUSIVE (never mis-recorded UNCERTAIN), so a retry
  // round can safely release exactly it.
  const entry = readJournal().resources.find((e) => e.kind === 'reader');
  assert.equal(entry.createStatus, 'EXCLUSIVE');
  assert.equal(entry.releaseStatus, 'PENDING');
  assert.match(entry.releaseError, /could not be started/);
  state.failDrop = false;
  const callsBefore = state.calls.length;
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 0);
  assert.equal(sqlCalls(/^DROP USER/, state.calls.slice(callsBefore)).length, 1);
  assert.equal(state.db.size, 0);
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assertNoSecretLeak(prepare, cleanup);
});

test('R4-D: password removal EACCES is RETAINED (journal kept); retry deletes only local state, zero DROP', async () => {
  reset('d-password');
  assert.equal((await cli('prepare')).code, 0);
  state.blockRm = new Set([passwordFile]);
  const first = await cli('cleanup');
  assert.equal(first.code, 1);
  const retained = statusEntry(first.output, 'RETAINED');
  assert.equal(retained.localErrors.length, 1);
  assert.equal(retained.localErrors[0].file, passwordFile);
  assert.equal(retained.localErrors[0].error, 'EACCES');
  assert.equal(state.db.size, 0); // resources already released and persisted RELEASED
  assert.deepEqual(present(), { journal: true, connection: false, password: true }); // journal NOT lost

  state.blockRm = new Set();
  const callsBefore = state.calls.length;
  const second = await cli('cleanup');
  assert.equal(second.code, 0);
  assert.equal(second.output.at(-1).status, 'CLEANED');
  assert.equal(state.calls.length, callsBefore); // zero DROP for already-RELEASED resources
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  assert.equal((await cli('prepare')).code, 0); // no false residue blocks a new run
  assert.equal((await cli('cleanup')).code, 0);
  assertNoSecretLeak(first, second);
});

test('R4-D-journal: journal removal failure is honestly reported; retry converges without DROPs', async () => {
  reset('d-journal');
  assert.equal((await cli('prepare')).code, 0);
  state.blockJournalRm = true; // the journal delete itself fails after all resources converged
  const first = await cli('cleanup');
  assert.equal(first.code, 1);
  const retained = statusEntry(first.output, 'RETAINED');
  assert.equal(retained.localErrors.length, 1);
  assert.equal(retained.localErrors[0].file, journalFile);
  assert.equal(retained.localErrors[0].error, 'EACCES');
  assert.equal(state.db.size, 0);
  assert.deepEqual(present(), { journal: true, connection: false, password: false });

  state.blockJournalRm = false;
  const callsBefore = state.calls.length;
  const second = await cli('cleanup');
  assert.equal(second.code, 0);
  assert.equal(state.calls.length, callsBefore); // zero database calls
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assertNoSecretLeak(first, second);
});

test('R4-D-prepare: prepare failure-path local removal failure keeps journal and reports; cleanup converges', async () => {
  reset('d-prepare');
  state.failFinalQuery = true; // resources get released, but password/connection were written
  state.blockRm = new Set([passwordFile]);
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  const failed = statusEntry(prepare.output, 'FAILED');
  assert.match(failed.error, /controlled final query failure/);
  assert.equal(failed.localErrors.length, 1);
  assert.equal(failed.localErrors[0].file, passwordFile);
  assert.equal(state.db.size, 0); // both resources released and persisted RELEASED
  assert.deepEqual(present(), { journal: true, connection: false, password: true }); // journal kept as the recovery record

  state.blockRm = new Set();
  const callsBefore = state.calls.length;
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 0);
  assert.equal(state.calls.length, callsBefore); // zero DROP for already-RELEASED resources
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  assertNoSecretLeak(prepare, cleanup);
});

test('R4-CONTROL: normal prepare, fresh cleanup, repeated cleanup (virtual-clock happy path)', async () => {
  reset('control');
  assert.equal((await cli('prepare')).code, 0);
  assert.equal(state.db.size, 2);
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 0);
  const cleaned = cleanup.output.at(-1);
  assert.equal(cleaned.status, 'CLEANED');
  assert.equal(
    cleaned.released.every((r) => r.late === undefined),
    true,
  );
  assert.deepEqual(cleaned.skippedReleased, []);
  assert.equal(state.db.size, 0);
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  assertNoSecretLeak(cleanup);
});

test.after(() => {
  process.chdir(originalCwd);
  const path = resolve(work);
  assert.ok(path.includes('h04-r4-boundary-'));
  fs.rmSync(path, { recursive: true, force: true });
});
