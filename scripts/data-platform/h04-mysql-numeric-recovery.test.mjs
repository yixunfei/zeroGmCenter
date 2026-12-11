// H04-MYSQL-NUMERIC-READ / R3 — FIXTURE-CLEANUP-01 A/B/C recovery tests.
// Executes the CURRENT production CLI (h04-mysql-numeric-fixture.mjs) in a VM with controlled
// SQL/transport/process boundaries (same pattern as the accepted V02 review script): no Docker,
// no credentials, no real database. The doubles call the current modules; fault injection is
// auditable state, never a mirror of production algorithms.
import test from 'node:test';
import assert from 'node:assert/strict';
import * as fs from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { SourceTextModule, SyntheticModule, createContext } from 'node:vm';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const fixturePath = join(root, 'scripts/data-platform/h04-mysql-numeric-fixture.mjs');
const source = fs.readFileSync(fixturePath, 'utf8');
const actualResources = await import(pathToFileURL(join(root, 'scripts/data-platform/mysql-fixture-resources.mjs')));
const actualOwnership = await import(
  pathToFileURL(join(root, 'scripts/data-platform/h04-mysql-numeric-ownership.mjs'))
);
const actualEnv = await import(pathToFileURL(join(root, 'scripts/data-platform/mysql-fixture-env.mjs')));
const actualBudget = await import(pathToFileURL(join(root, 'scripts/data-platform/mysql-fixture-budget.mjs')));
const work = fs.mkdtempSync(join(tmpdir(), 'h04-r3-recovery-'));
const originalCwd = process.cwd();
const build = 'target-h04-mysql-numeric-read-d01';
const journalFile = join(build, 'h04-mysql-numeric-ownership.json');
const connectionFile = join(build, 'h04-mysql-numeric-connection.json');
const passwordFile = join(build, 'h04-mysql-numeric-reader.password');
const state = {
  resources: new Set(),
  calls: [],
  run: 0,
  failDrop: false,
  failReaderDrop: false,
  failGrant: false,
  uncertainReaderCreate: false,
};

// Deterministic run ids per scenario: the double DEFINES the id sequence, so expected names
// below come from the injected boundary, not from re-implementing production logic.
const runIdFor = (n) => n.toString(16).padStart(20, '0');
const schemaFor = (n) => `h04_fx_${runIdFor(n)}num`;
const readerFor = (n) => `h04_fx_${runIdFor(n).slice(0, 12)}num`;

function admin(_container, sql, label, { onSuccess } = {}) {
  state.calls.push({ label, sql });
  const grant = sql.match(/^GRANT SELECT, SHOW VIEW ON \S+ TO '(\w+)'@'%';$/);
  const createSchema = sql.match(/^CREATE SCHEMA (\w+);/);
  const createReader = sql.match(/CREATE USER ''(\w+)''/);
  const dropSchema = sql.match(/^DROP SCHEMA (\w+);/);
  const dropReader = sql.match(/^DROP USER IF EXISTS `(\w+)`;/);
  if (grant) {
    if (state.failGrant) throw new Error(label + ': exit 1; database output suppressed');
  } else if (createSchema || createReader) {
    const name = (createSchema || createReader)[1];
    if (createReader && state.uncertainReaderCreate)
      // Dispatched but unconfirmed CREATE: the boundary's real UNKNOWN outcome class.
      throw Object.assign(new Error(label + ': timed out; resource outcome may be uncertain'), { outcome: 'UNKNOWN' });
    if (state.resources.has(name)) throw new Error(label + ': exit 1; database output suppressed'); // collision
    state.resources.add(name);
  } else if (dropSchema || dropReader) {
    if (state.failDrop || (state.failReaderDrop && dropReader))
      // Retryable release failure = provably never dispatched (command could not start);
      // a dispatched-but-unconfirmed DROP would be UNKNOWN and never retried (R5).
      throw Object.assign(new Error(label + ': command could not be started: ENOENT'), { outcome: 'NOT_STARTED' });
    const name = (dropSchema || dropReader)[1];
    if (dropSchema && !state.resources.has(name)) throw new Error(label + ': schema does not exist');
    state.resources.delete(name);
  } else throw new Error('unexpected SQL in controlled boundary');
  onSuccess?.();
  return {};
}

async function cli(args) {
  const output = [];
  const context = createContext({
    console: { log: (x) => output.push(JSON.parse(x)), error: (x) => output.push(JSON.parse(x)) },
  });
  const imports = {
    'node:fs': fs,
    'node:child_process': {
      spawnSync: (_cmd, argv) => {
        if (argv[0] === 'port') return { status: 0, stdout: '127.0.0.1:3306' };
        if (argv[0] === 'exec' && argv[2] === 'cat') return { status: 0, stdout: 'synthetic-test-value' };
        throw new Error('external process forbidden');
      },
    },
    'node:process': {
      argv: ['node', fixturePath, ...args],
      exit: (code) => {
        throw Object.assign(new Error('test exit'), { exitCode: code });
      },
    },
    './mysql-fixture-resources.mjs': {
      ...actualResources,
      newRunId: () => runIdFor(++state.run),
      createResourceOwner: (options) => actualResources.createResourceOwner({ ...options, admin }),
    },
    './mysql-fixture-env.mjs': actualEnv,
    './mysql-fixture-budget.mjs': actualBudget,
    './h04-mysql-numeric-ownership.mjs': {
      ...actualOwnership,
      createJournalOwner: (options) => actualOwnership.createJournalOwner({ ...options, admin }),
    },
    './mysql-fixture-transport.mjs': {
      createMysqlTransport: () => ({
        execute: async () => {},
        query: async () => [{ players_rows: 428, slice_rows: 7 }],
      }),
    },
    './mysql-fixture-run.mjs': { runMysqlFixture: async () => ({ ok: true }) },
  };
  const module = new SourceTextModule(source, { context, identifier: fixturePath });
  await module.link(async (specifier) => {
    const values = imports[specifier];
    assert.ok(values, 'unexpected module: ' + specifier);
    return new SyntheticModule(
      Object.keys(values),
      function () {
        for (const [key, value] of Object.entries(values)) this.setExport(key, value);
      },
      { context },
    );
  });
  let code = 0;
  try {
    await module.evaluate();
  } catch (error) {
    if (error.exitCode === undefined) throw error;
    code = error.exitCode;
  }
  return { code, output };
}

function reset(name) {
  const dir = join(work, name);
  fs.mkdirSync(dir, { recursive: true });
  process.chdir(dir);
  state.resources.clear();
  state.calls = [];
  state.run = 0;
  state.failDrop = false;
  state.failReaderDrop = false;
  state.failGrant = false;
  state.uncertainReaderCreate = false;
}

const readJournal = () => JSON.parse(fs.readFileSync(journalFile, 'utf8'));
const dropCalls = (calls, pattern) => calls.filter((c) => pattern.test(c.sql));
// The VM exit() stub throws, so after any exit(1) path the CLI's outer catch appends a
// trailing FAILED line (in a real process exit terminates immediately). Look up the
// semantically relevant line by status instead of relying on output order.
const statusEntry = (output, status) => output.filter((item) => item.status === status).at(-1);

test('RECOVERY-A1: prepare refuses ANY state-file residue without touching the database', async () => {
  // (a) journal-only residue from a failed prepare whose failure-path DROP also failed.
  reset('a1-journal');
  state.failDrop = true;
  assert.equal((await cli(['prepare', '--fault-after=schema'])).code, 1);
  assert.equal(fs.existsSync(journalFile), true);
  assert.equal(fs.existsSync(connectionFile), false);
  const before = fs.readFileSync(journalFile, 'utf8');
  const callsBefore = state.calls.length;
  const refused = await cli(['prepare']);
  assert.equal(refused.code, 1);
  // Production state paths use forward slashes (template literals), independent of OS joins.
  assert.deepEqual(statusEntry(refused.output, 'REFUSED').files, [
    'target-h04-mysql-numeric-read-d01/h04-mysql-numeric-ownership.json',
  ]);
  assert.equal(state.calls.length, callsBefore); // zero database calls
  assert.equal(fs.readFileSync(journalFile, 'utf8'), before); // never overwritten

  // (b) connection-only residue, (c) password-only residue, (d) unreadable-as-file residue.
  for (const [name, file] of [
    ['a1-connection', connectionFile],
    ['a1-password', passwordFile],
  ]) {
    reset(name);
    fs.mkdirSync(build, { recursive: true });
    fs.writeFileSync(file, 'residue');
    const result = await cli(['prepare']);
    assert.equal(result.code, 1);
    assert.ok(statusEntry(result.output, 'REFUSED'));
    assert.equal(state.calls.length, 0);
  }
  reset('a1-unreadable');
  fs.mkdirSync(journalFile, { recursive: true }); // a directory: exists but not a readable file
  const unreadable = await cli(['prepare']);
  assert.equal(unreadable.code, 1);
  assert.ok(statusEntry(unreadable.output, 'REFUSED')); // not treated as missing
  assert.equal(state.calls.length, 0);
});

test('RECOVERY-A2: journal-only residue recovers without a connection descriptor', async () => {
  reset('a2');
  state.failDrop = true;
  assert.equal((await cli(['prepare', '--fault-after=schema'])).code, 1);
  assert.equal(fs.existsSync(connectionFile), false);
  state.failDrop = false;
  const callsBefore = state.calls.length;
  const cleanup = await cli(['cleanup']);
  assert.equal(cleanup.code, 0);
  assert.equal(cleanup.output.at(-1).status, 'CLEANED'); // journal alone drove the DROP
  assert.equal(dropCalls(state.calls.slice(callsBefore), /^DROP SCHEMA/).length, 1);
  assert.equal(state.resources.size, 0);
  assert.equal([journalFile, connectionFile, passwordFile].some(fs.existsSync), false);
  assert.equal((await cli(['cleanup'])).output[0].status, 'NOTHING_TO_CLEAN');
  // And a subsequent prepare is no longer blocked or able to orphan the old identity.
  assert.equal((await cli(['prepare'])).code, 0);
  assert.equal(readJournal().container, 'gmweb-fixture-mysql');
});

test('RECOVERY-A3: legacy journal residue is REFUSED with diagnostics, never dropped, never overwritten', async () => {
  reset('a3');
  fs.mkdirSync(build, { recursive: true });
  const legacyName = schemaFor(9);
  const legacy = {
    version: 1,
    resources: [{ version: 1, kind: 'schema', name: legacyName, createStatus: 'EXCLUSIVE' }],
  };
  fs.writeFileSync(journalFile, JSON.stringify(legacy));
  const cleanup = await cli(['cleanup']);
  assert.equal(cleanup.code, 1);
  const refused = statusEntry(cleanup.output, 'REFUSED');
  assert.match(refused.reason, /unsupported ownership journal version: 1/);
  assert.deepEqual(refused.retainedCandidates, [legacyName]);
  assert.equal(state.calls.length, 0); // zero DROP for legacy residue
  assert.equal(fs.existsSync(journalFile), true); // diagnostics kept
  assert.equal((await cli(['prepare'])).code, 1); // and prepare refuses to overwrite it
  assert.equal(state.calls.length, 0);
});

test('RECOVERY-A4: missing or corrupt connection recovers via journal; unverifiable residue is REFUSED', async () => {
  // Corrupt connection + valid v2 journal: journal-driven cleanup succeeds.
  reset('a4-corrupt');
  assert.equal((await cli(['prepare'])).code, 0);
  fs.writeFileSync(connectionFile, 'not json{');
  const cleanup = await cli(['cleanup']);
  assert.equal(cleanup.code, 0);
  assert.equal(cleanup.output.at(-1).status, 'CLEANED');
  assert.equal(state.resources.size, 0);
  assert.equal([journalFile, connectionFile, passwordFile].some(fs.existsSync), false);

  // Corrupt connection alone (no journal): ownership not verifiable, nothing dropped.
  reset('a4-unverifiable');
  fs.mkdirSync(build, { recursive: true });
  fs.writeFileSync(connectionFile, 'not json{');
  const refused = await cli(['cleanup']);
  assert.equal(refused.code, 1);
  assert.match(statusEntry(refused.output, 'REFUSED').reason, /ownership not verifiable/);
  assert.equal(state.calls.length, 0);
  assert.equal(fs.existsSync(connectionFile), true); // state kept for diagnosis

  // Missing connection (deleted) + valid journal still recovers.
  reset('a4-missing');
  assert.equal((await cli(['prepare'])).code, 0);
  fs.rmSync(connectionFile);
  assert.equal((await cli(['cleanup'])).code, 0);
  assert.equal(state.resources.size, 0);
  assert.equal([journalFile, passwordFile].some(fs.existsSync), false);
});

test('RECOVERY-B1: partial cleanup persists release results; retry converges and removes credentials', async () => {
  reset('b1');
  assert.equal((await cli(['prepare'])).code, 0);
  state.failReaderDrop = true;
  const first = await cli(['cleanup']);
  assert.equal(first.code, 1);
  assert.ok(statusEntry(first.output, 'RETAINED'));
  assert.equal(state.resources.size, 1); // schema dropped, reader retained
  // Persisted per-resource results: schema RELEASED, reader PENDING with its error.
  const journal = readJournal();
  const readerEntry = journal.resources.find((e) => e.kind === 'reader');
  const schemaEntry = journal.resources.find((e) => e.kind === 'schema');
  assert.equal(schemaEntry.releaseStatus, 'RELEASED');
  assert.equal(readerEntry.releaseStatus, 'PENDING');
  assert.match(readerEntry.releaseError, /could not be started/);

  state.failReaderDrop = false;
  const callsBefore = state.calls.length;
  const retry = await cli(['cleanup']);
  assert.equal(retry.code, 0);
  assert.equal(retry.output.at(-1).status, 'CLEANED');
  assert.deepEqual(retry.output.at(-1).skippedReleased, [schemaEntry.name]); // idempotent recognition
  // Round 2 issues ONLY the pending reader DROP — the released schema is never re-dropped
  // (DROP SCHEMA without IF EXISTS would fail, and a foreign same-named schema must never be hit).
  const roundTwo = state.calls.slice(callsBefore);
  assert.equal(dropCalls(roundTwo, /^DROP USER/).length, 1);
  assert.equal(dropCalls(roundTwo, /^DROP SCHEMA/).length, 0);
  assert.equal(state.resources.size, 0);
  assert.equal([journalFile, connectionFile, passwordFile].some(fs.existsSync), false);
  assert.equal((await cli(['cleanup'])).output[0].status, 'NOTHING_TO_CLEAN');
});

test('RECOVERY-B2: repeated release failure keeps remaining identity (no green light)', async () => {
  reset('b2');
  assert.equal((await cli(['prepare'])).code, 0);
  state.failReaderDrop = true;
  assert.equal((await cli(['cleanup'])).code, 1);
  const second = await cli(['cleanup']);
  assert.equal(second.code, 1);
  assert.ok(statusEntry(second.output, 'RETAINED'));
  const journal = readJournal();
  assert.equal(journal.resources.find((e) => e.kind === 'reader').releaseStatus, 'PENDING');
  assert.equal(state.resources.size, 1); // reader identity retained
  assert.equal([journalFile, connectionFile, passwordFile].every(fs.existsSync), true); // credentials kept
});

test('RECOVERY-C1: GRANT failure after confirmed CREATE drops exactly this run reader, no residue', async () => {
  reset('c1');
  state.failGrant = true;
  const prepare = await cli(['prepare']);
  assert.equal(prepare.code, 1);
  assert.ok(statusEntry(prepare.output, 'FAILED'));
  // The reader was confirmed-created before the GRANT failed, so the bounded failure path
  // released it: this run leaves zero resources and zero state files behind.
  assert.equal(dropCalls(state.calls, /^CREATE SCHEMA/).length, 1);
  assert.equal(dropCalls(state.calls, /CREATE USER/).length, 1);
  assert.equal(dropCalls(state.calls, /^GRANT SELECT/).length, 1);
  assert.equal(dropCalls(state.calls, /^DROP USER IF EXISTS/).length, 1);
  assert.equal(dropCalls(state.calls, /^DROP SCHEMA/).length, 1);
  assert.equal(state.resources.size, 0);
  assert.equal([journalFile, connectionFile, passwordFile].some(fs.existsSync), false);
});

test('RECOVERY-C2: CREATE collision records UNCERTAIN candidate, zero DROP, RETAINED diagnosis', async () => {
  reset('c2');
  state.resources.add(readerFor(1)); // foreign account with the colliding name already exists
  const prepare = await cli(['prepare']);
  assert.equal(prepare.code, 1);
  assert.ok(statusEntry(prepare.output, 'FAILED'));
  // Zero DROP for the colliding reader name; the schema this run created IS released.
  assert.equal(dropCalls(state.calls, /^DROP USER/).length, 0);
  assert.equal(dropCalls(state.calls, /^DROP SCHEMA/).length, 1);
  assert.equal(state.resources.has(readerFor(1)), true); // foreign account untouched
  const journal = readJournal();
  assert.equal(journal.resources.find((e) => e.kind === 'reader').createStatus, 'UNCERTAIN');

  const cleanup = await cli(['cleanup']);
  assert.equal(cleanup.code, 1);
  const retained = statusEntry(cleanup.output, 'RETAINED');
  assert.deepEqual(retained.uncertainCandidates, [readerFor(1)]);
  const cleanupCalls = state.calls.filter((c) => /^DROP/.test(c.sql));
  assert.equal(cleanupCalls.length, 1); // only the prepare-time schema DROP ever happened
  assert.equal((await cli(['prepare'])).code, 1); // candidate identity keeps prepare refused
  assert.equal(state.resources.has(readerFor(1)), true);
});

test('RECOVERY-C3: uncertain CREATE outcome records UNCERTAIN candidate, zero DROP', async () => {
  reset('c3');
  state.uncertainReaderCreate = true;
  const prepare = await cli(['prepare']);
  assert.equal(prepare.code, 1);
  assert.equal(dropCalls(state.calls, /^DROP USER/).length, 0);
  const journal = readJournal();
  const readerEntry = journal.resources.find((e) => e.kind === 'reader');
  assert.equal(readerEntry.createStatus, 'UNCERTAIN');
  assert.equal(readerEntry.releaseStatus, 'NONE');
  assert.equal(fs.existsSync(journalFile), true); // candidate identity kept for diagnosis
});

test('RECOVERY-CONTROL: normal prepare, fresh cleanup, repeated cleanup (cross-process happy path)', async () => {
  reset('control');
  const prepare = await cli(['prepare']);
  assert.equal(prepare.code, 0);
  assert.equal(prepare.output.at(-1).status, 'PREPARED');
  assert.equal(state.resources.size, 2);
  const journal = readJournal();
  assert.equal(journal.version, 3);
  assert.equal(journal.container, 'gmweb-fixture-mysql');
  assert.equal(typeof journal.runId, 'string');
  assert.deepEqual(
    journal.resources.map((e) => [e.kind, e.createStatus, e.releaseStatus]),
    [
      ['schema', 'EXCLUSIVE', 'PENDING'],
      ['reader', 'EXCLUSIVE', 'PENDING'],
    ],
  );
  const cleanup = await cli(['cleanup']);
  assert.equal(cleanup.code, 0);
  assert.equal(cleanup.output.at(-1).status, 'CLEANED');
  assert.deepEqual(cleanup.output.at(-1).skippedReleased, []);
  assert.equal(state.resources.size, 0);
  assert.equal([journalFile, connectionFile, passwordFile].some(fs.existsSync), false);
  assert.equal((await cli(['cleanup'])).output[0].status, 'NOTHING_TO_CLEAN');
  // The synthetic secret never leaks into any CLI output line.
  assert.equal(JSON.stringify([prepare.output, cleanup.output]).includes('synthetic-test-value'), false);
});

test.after(() => {
  process.chdir(originalCwd);
  const path = resolve(work);
  assert.ok(path.includes('h04-r3-recovery-'));
  fs.rmSync(path, { recursive: true, force: true });
});
