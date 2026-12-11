// H04-MYSQL-NUMERIC-READ / R5 — FIXTURE-CLEANUP-01 A0/B0 fixed-boundary tests.
// Executes the CURRENT production CLI (h04-mysql-numeric-fixture.mjs) in a VM with the REAL
// adminSql/budget/ownership/resource modules (same pattern as the accepted R4 tests); only the
// SQL child process, the clock, the transport/run and selected spawn calls are doubled. Side
// effects are applied to the controlled "database" BEFORE the clock is advanced, so ordering is
// real. Outcome classes come from the real adminSql boundary (NOT_STARTED / UNKNOWN /
// confirmed), never from error strings. No Docker, no credentials, no real database.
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
const work = fs.mkdtempSync(join(tmpdir(), 'h04-r5-boundary-'));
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
    pauseBeforeFirstCreate: false,
    consumeBudgetOnSecretRead: false,
    failReaderDropStart: false,
  });
}

// Controlled database: apply the side effect FIRST, then (for unknown modes) withhold the
// acknowledgement — the dispatched-then-unknown ordering is real, not an Nth-guard fake.
// state.calls records statements that actually REACHED the database: the cannot-start failure
// (R5's retryable NOT_STARTED class) is returned before the push.
function databaseResult(sql, label) {
  const createSchema = sql.match(/^CREATE SCHEMA (\w+);/);
  const createReader = sql.match(/CREATE USER ''(\w+)''/);
  const dropSchema = sql.match(/^DROP SCHEMA (\w+);/);
  const dropReader = sql.match(/^DROP USER IF EXISTS `(\w+)`;/);
  if (dropReader && state.failReaderDropStart)
    return { status: null, timedOut: false, startError: 'ENOENT', stdout: '', stderr: '' };
  state.calls.push({ sql, label });
  if (createSchema || createReader) {
    const name = (createSchema || createReader)[1];
    if (state.db.has(name)) return { status: 1, timedOut: false };
    state.db.set(name, 'this-run');
    if (createSchema && state.mode === 'create-unknown') return { status: null, timedOut: true };
  } else if (dropSchema || dropReader) {
    const name = (dropSchema || dropReader)[1];
    if (dropSchema && !state.db.has(name)) return { status: 1, timedOut: false };
    // B0: the server applied the DROP, but the client never receives the acknowledgement.
    if (dropReader && state.mode === 'drop-unknown') {
      state.db.delete(name);
      return { status: null, timedOut: true };
    }
    // B0: the DROP was dispatched, timed out, and the server did NOT apply it.
    if (dropReader && state.mode === 'drop-unknown-kept') return { status: null, timedOut: true };
    state.db.delete(name);
  } else assert.match(sql, /^GRANT SELECT,/);
  return { status: 0, timedOut: false };
}

const admin = (container, sql, label, options) =>
  actualEnv.adminSql(container, sql, label, { ...options, run: () => databaseResult(sql, label) });
const virtualDeadline = (options = {}) => actualBudget.createDeadline({ ...options, now: () => state.clock });

async function cli(mode) {
  const output = [];
  const imports = {
    'node:fs': fs,
    'node:process': {
      argv: ['node', fixturePath, mode],
      exit: (code) => {
        throw Object.assign(new Error('controlled exit'), { exitCode: code });
      },
    },
    'node:child_process': {
      spawnSync: (_cmd, args) => {
        if (args[0] === 'port') return { status: 0, stdout: '127.0.0.1:3306' };
        if (args[0] === 'exec' && args[2] === 'cat') {
          // A0 reader scenario: reading the reader secret consumes the remaining prepare budget
          // BEFORE the CREATE USER is ever dispatched.
          if (state.consumeBudgetOnSecretRead) state.clock += 180001;
          return { status: 0, stdout: 'synthetic-r5-value' };
        }
        throw new Error('external process forbidden');
      },
    },
    './mysql-fixture-env.mjs': actualEnv,
    './mysql-fixture-budget.mjs': { ...actualBudget, createDeadline: virtualDeadline },
    './mysql-fixture-resources.mjs': {
      ...actualResources,
      newRunId: () => {
        // A0 schema scenario: suspension after deadline creation, before the first CREATE.
        if (state.pauseBeforeFirstCreate) state.clock += 180001;
        return runIdFor(++state.run);
      },
      createResourceOwner: (options) => actualResources.createResourceOwner({ ...options, admin }),
    },
    './h04-mysql-numeric-ownership.mjs': {
      ...actualOwnership,
      createJournalOwner: (options) =>
        actualOwnership.createJournalOwner({ ...options, budget: virtualDeadline({ durationMs: 30000 }), admin }),
    },
    './mysql-fixture-transport.mjs': {
      createMysqlTransport: () => ({
        execute: async () => {},
        query: async () => [{ players_rows: 428, slice_rows: 7 }],
      }),
    },
    './mysql-fixture-run.mjs': { runMysqlFixture: async () => ({ ok: true }) },
  };
  // V06-style same-source injection (no node:vm), matching the r4 channel change in D05: the
  // CLI source is evaluated verbatim; ONLY its nine import declarations are bound to the
  // dependency table above.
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
const statusEntry = (output, status) =>
  output.filter((item) => item.status === status && item.error !== 'controlled exit').at(-1) ??
  output.filter((item) => item.status === status).at(-1);
const sqlCalls = (pattern, calls = state.calls) => calls.filter((c) => pattern.test(c.sql));
const assertNoSecretLeak = (...results) => {
  for (const result of results) assert.equal(JSON.stringify(result.output).includes('synthetic-r5-value'), false);
};

test('R5-A0-schema: budget precheck before the first CREATE is NOT_STARTED — no candidate, real failure, converges', async () => {
  reset('a0-schema');
  state.pauseBeforeFirstCreate = true; // deadline created, then the process stalls before CREATE
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  // The REAL budget failure is reported as-is; no fake resource identity is invented.
  assert.match(statusEntry(prepare.output, 'FAILED').error, /deadline/);
  assert.equal(fs.existsSync(journalFile), false); // zero candidates for the never-attempted CREATE
  assert.equal(sqlCalls(/^CREATE SCHEMA/).length, 0); // the CREATE was never dispatched
  assert.equal(sqlCalls(/^DROP/).length, 0); // zero DROP for a resource that never existed
  assert.equal(state.db.size, 0);

  // No residue: cleanup converges idempotently and a normal prepare is not blocked.
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  state.pauseBeforeFirstCreate = false;
  assert.equal((await cli('prepare')).code, 0);
  assert.equal((await cli('cleanup')).code, 0);
  assert.equal(state.db.size, 0);
  assertNoSecretLeak(prepare);
});

test('R5-A0-reader: secret read consumes the budget before CREATE USER — no reader candidate; confirmed schema precisely released', async () => {
  reset('a0-reader');
  state.consumeBudgetOnSecretRead = true; // earlier steps succeed, the secret read exhausts the budget
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  assert.match(statusEntry(prepare.output, 'FAILED').error, /deadline/);
  // The reader was never attempted: zero reader CREATE, zero reader DROP.
  assert.equal(sqlCalls(/CREATE USER/).length, 0);
  assert.equal(sqlCalls(/^DROP USER/).length, 0);
  // The confirmed schema is still precisely released (bounded exact cleanup, not blanket).
  assert.equal(sqlCalls(/^DROP SCHEMA/).length, 1);
  assert.equal(state.db.size, 0);
  // No unresolved candidate survived: with the schema released the journal converged and the
  // whole local state (including the journal itself) was removed — a reader candidate would
  // have kept the journal on disk as RETAINED residue.
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assert.equal((await cli('cleanup')).output[0].status, 'NOTHING_TO_CLEAN');
  assertNoSecretLeak(prepare);
});

test('R5-A0-control: an actually dispatched CREATE with unknown outcome still keeps its UNCERTAIN candidate', async () => {
  reset('a0-control');
  state.mode = 'create-unknown'; // CREATE dispatched, side effect applied, then timedOut
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  const journal = readJournal();
  assert.equal(journal.resources[0].createStatus, 'UNCERTAIN'); // unknown outcome keeps identity
  assert.equal(state.db.has(schemaFor(1)), true);
  assert.equal(sqlCalls(/^DROP/).length, 0);
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 1);
  assert.deepEqual(statusEntry(cleanup.output, 'RETAINED').uncertainCandidates, [schemaFor(1)]);
  assert.equal(present().journal, true);
  assertNoSecretLeak(prepare, cleanup);
});

test('R5-B0: DROP applied then unknown — persisted UNKNOWN, next process zero DROP, foreign replacement untouched', async () => {
  reset('b0-unknown');
  assert.equal((await cli('prepare')).code, 0);
  const reader = readerFor(1);
  state.mode = 'drop-unknown'; // server applied the reader DROP, client got timedOut
  const first = await cli('cleanup');
  assert.equal(first.code, 1);
  const retained = statusEntry(first.output, 'RETAINED');
  // The unknown outcome happened in THIS round: the release record itself reports UNKNOWN.
  assert.equal(retained.releases.find((r) => r.name === reader).status, 'UNKNOWN');
  assert.equal(state.db.size, 0); // schema dropped; reader already gone server-side
  // Full unknown-outcome diagnostics stay on disk: run/container identity, kind, name, stage.
  const journal = readJournal();
  const entry = journal.resources.find((e) => e.name === reader);
  assert.equal(entry.kind, 'reader');
  assert.equal(entry.createStatus, 'EXCLUSIVE');
  assert.equal(entry.releaseStatus, 'UNKNOWN');
  assert.match(entry.releaseError, /timed out/);
  assert.equal(journal.runId.length > 0, true);
  assert.equal(journal.container, 'gmweb-fixture-mysql');
  assert.equal(journal.resources.find((e) => e.kind === 'schema').releaseStatus, 'RELEASED');

  // A foreign creator rebuilds the same name; the next process must never auto-adopt+DROP it.
  state.db.set(reader, 'foreign-replacement');
  state.mode = '';
  const callsBefore = state.calls.length;
  const second = await cli('cleanup');
  assert.equal(second.code, 1);
  const secondRetained = statusEntry(second.output, 'RETAINED');
  assert.deepEqual(secondRetained.unknownReleases, [reader]); // loaded UNKNOWN identity, kept for review
  assert.equal(state.calls.length, callsBefore); // zero DROP rounds: no blind retry of UNKNOWN
  assert.equal(state.db.get(reader), 'foreign-replacement'); // foreign resource untouched
  assert.equal(readJournal().resources.find((e) => e.name === reader).releaseStatus, 'UNKNOWN'); // mark unchanged
  const refused = await cli('prepare');
  assert.equal(refused.code, 1);
  assert.ok(statusEntry(refused.output, 'REFUSED')); // prepare still refuses to overwrite
  assert.equal(state.calls.length, callsBefore);
  assertNoSecretLeak(first, second, refused);
});

test('R5-B0-kept: an unknown DROP that did NOT take effect is also never blindly retried', async () => {
  reset('b0-kept');
  assert.equal((await cli('prepare')).code, 0);
  const reader = readerFor(1);
  state.mode = 'drop-unknown-kept'; // dispatched, timed out, server kept the resource
  const first = await cli('cleanup');
  assert.equal(first.code, 1);
  assert.ok(statusEntry(first.output, 'RETAINED'));
  assert.equal(state.db.has(reader), true); // the resource really still exists
  assert.equal(readJournal().resources.find((e) => e.name === reader).releaseStatus, 'UNKNOWN');

  // No guessing: the unknown outcome keeps the resource and identity for human review.
  state.mode = '';
  const callsBefore = state.calls.length;
  const second = await cli('cleanup');
  assert.equal(second.code, 1);
  assert.equal(state.calls.length, callsBefore); // zero DROP
  assert.equal(state.db.has(reader), true);
  assert.equal(readJournal().resources.find((e) => e.name === reader).releaseStatus, 'UNKNOWN');
  assertNoSecretLeak(first, second);
});

test('R5-B0-retryable: provably-not-started reader DROP stays PENDING; retry converges reader-only', async () => {
  reset('b0-retryable');
  assert.equal((await cli('prepare')).code, 0);
  const reader = readerFor(1);
  state.failReaderDropStart = true; // reader DROP command cannot start (spawn ENOENT): provably no side effect
  const first = await cli('cleanup');
  assert.equal(first.code, 1);
  assert.ok(statusEntry(first.output, 'RETAINED'));
  // Reader failure (retryable) + schema success (RELEASED): the documented partial-release shape.
  assert.equal(sqlCalls(/^DROP USER/).length, 0); // the cannot-start DROP never reached the database
  const journal = readJournal();
  assert.equal(journal.resources.find((e) => e.name === reader).releaseStatus, 'PENDING');
  assert.match(journal.resources.find((e) => e.name === reader).releaseError, /could not be started/);
  assert.equal(journal.resources.find((e) => e.kind === 'schema').releaseStatus, 'RELEASED');
  assert.equal(state.db.has(reader), true);

  state.failReaderDropStart = false;
  const callsBefore = state.calls.length;
  const second = await cli('cleanup');
  assert.equal(second.code, 0);
  assert.equal(second.output.at(-1).status, 'CLEANED');
  const roundTwo = state.calls.slice(callsBefore);
  assert.equal(sqlCalls(/^DROP USER/, roundTwo).length, 1); // only the provably-pending reader
  assert.equal(sqlCalls(/^DROP SCHEMA/, roundTwo).length, 0); // released schema never re-dropped
  assert.deepEqual(second.output.at(-1).skippedReleased, [schemaFor(1)]);
  assert.equal(state.db.size, 0);
  assert.deepEqual(present(), { journal: false, connection: false, password: false });
  assertNoSecretLeak(first, second);
});

test('R5-B0-legacy: a v2 journal lacks the unknown-release distinction — REFUSED, kept, never adopted', async () => {
  reset('b0-legacy');
  fs.mkdirSync(build, { recursive: true });
  const reader = readerFor(9);
  state.db.set(reader, 'possibly-foreign');
  // v2 (pre-R5) journals cannot tell a retryable FAILED release from an unknown-outcome one:
  // the information needed to judge drop eligibility is missing, so the journal is refused
  // outright — identity kept, nothing dropped, never silently adopted.
  fs.writeFileSync(
    journalFile,
    JSON.stringify({
      version: 2,
      runId: runIdFor(9),
      container: 'gmweb-fixture-mysql',
      resources: [{ kind: 'reader', name: reader, createStatus: 'EXCLUSIVE', releaseStatus: 'PENDING' }],
    }),
  );
  const onDiskBefore = fs.readFileSync(journalFile, 'utf8');
  const cleanup = await cli('cleanup');
  assert.equal(cleanup.code, 1);
  const refused = statusEntry(cleanup.output, 'REFUSED');
  assert.match(refused.reason, /unsupported ownership journal version: 2/);
  assert.deepEqual(refused.retainedCandidates, [reader]);
  assert.equal(state.calls.length, 0); // zero DROP for unverifiable ownership
  assert.equal(fs.readFileSync(journalFile, 'utf8'), onDiskBefore); // state never discarded
  assert.equal(state.db.get(reader), 'possibly-foreign');
  const prepare = await cli('prepare');
  assert.equal(prepare.code, 1);
  assert.ok(statusEntry(prepare.output, 'REFUSED')); // never overwritten by a new run
  assert.equal(state.calls.length, 0);
  assertNoSecretLeak(cleanup, prepare);
});

test.after(() => {
  process.chdir(originalCwd);
  const path = resolve(work);
  assert.ok(path.includes('h04-r5-boundary-'));
  fs.rmSync(path, { recursive: true, force: true });
});
