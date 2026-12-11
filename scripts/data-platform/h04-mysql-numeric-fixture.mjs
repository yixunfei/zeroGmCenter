#!/usr/bin/env node
// H04-MYSQL-NUMERIC-READ-D02: temporary MySQL fixture for the numeric read slice.
// prepare: exclusive h04_fx_ schema -> run the accepted fixture executor once ->
//          create the slice-owned h04_numeric_read table -> create an exclusive read-only
//          account -> write the connection descriptor + password file under the slice build dir.
// cleanup: release exactly the PENDING EXCLUSIVE resources recorded in the ownership journal
//          written by prepare (cross-process ownership; unregistered/colliding/uncertain names
//          are never dropped; the journal alone drives recovery when the connection descriptor
//          is missing or corrupt; each DROP outcome is persisted for idempotent retry), then
//          remove the local secret files. Credentials never appear in argv or stdout.
import { spawnSync } from 'node:child_process';
import { mkdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { argv, exit } from 'node:process';
import { createMysqlTransport } from './mysql-fixture-transport.mjs';
import {
  createResourceOwner,
  newRunId,
  isOwnedSchema,
  isOwnedReader,
  dropReaderSql,
} from './mysql-fixture-resources.mjs';
import { readerCreateSql, readerGrantSql } from './mysql-fixture-env.mjs';
import { runMysqlFixture } from './mysql-fixture-run.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';
import {
  createJournalOwner,
  createJournalWriter,
  journalCandidateNames,
  removeJournal,
} from './h04-mysql-numeric-ownership.mjs';

const DEFAULT_CONTAINER = 'gmweb-fixture-mysql';
const BUILD_DIR = 'target-h04-mysql-numeric-read-d01';
const CONNECTION_FILE = `${BUILD_DIR}/h04-mysql-numeric-connection.json`;
const PASSWORD_FILE = `${BUILD_DIR}/h04-mysql-numeric-reader.password`;
const JOURNAL_FILE = `${BUILD_DIR}/h04-mysql-numeric-ownership.json`;
// R3: prepare/cleanup decisions consider ALL persistent slice state, never only the connection.
const STATE_FILES = [JOURNAL_FILE, CONNECTION_FILE, PASSWORD_FILE];

function parseArgs(args) {
  const options = { mode: 'prepare', container: DEFAULT_CONTAINER, faultAfter: null };
  for (let index = 0; index < args.length; index++) {
    const arg = args[index];
    if (arg === 'prepare' || arg === 'cleanup') options.mode = arg;
    else if (arg === '--container') options.container = args[++index];
    else if (arg.startsWith('--fault-after=')) {
      // Test-only fault injection (D02 evidence): throw a controlled error right AFTER the named
      // prepare stage succeeds, so the bounded failure-path cleanup is observable on real MySQL.
      const stage = arg.slice('--fault-after='.length);
      if (!['schema', 'fixture', 'ddl', 'dml', 'reader'].includes(stage)) {
        console.error(`unknown fault stage: ${stage}`);
        exit(2);
      }
      options.faultAfter = stage;
    } else {
      console.error(`unknown argument: ${arg}`);
      exit(2);
    }
  }
  return options;
}

const fault = (options, stage) => {
  if (options.faultAfter === stage) throw new Error(`injected fault after ${stage}`);
};

function dockerPort(container) {
  const result = spawnSync('docker', ['port', container, '3306'], { encoding: 'utf8' });
  if (result.status !== 0 || !result.stdout.trim()) throw new Error(`mysql container port unavailable: ${container}`);
  const endpoint = result.stdout.trim().split(/\r?\n/)[0].trim();
  const separator = endpoint.lastIndexOf(':');
  if (separator <= 0) throw new Error(`unexpected docker port output: ${endpoint}`);
  const host = endpoint.slice(0, separator);
  const port = endpoint.slice(separator + 1);
  if (!host || !/^\d+$/.test(port)) throw new Error(`unexpected docker port output: ${endpoint}`);
  return { host, port: Number(port) };
}

function readReaderSecret(container) {
  const result = spawnSync('docker', ['exec', container, 'cat', '/run/secrets/mysql_reader'], { encoding: 'utf8' });
  if (result.status !== 0 || !result.stdout) throw new Error('mysql_reader secret unavailable in container');
  return result.stdout.trim();
}

const SLICE_TABLE_DDL = [
  'CREATE TABLE h04_numeric_read (',
  '  id INT NOT NULL PRIMARY KEY,',
  '  dec7 DECIMAL(12,7) NULL,',
  '  dec6 DECIMAL(10,6) NULL,',
  '  big_signed BIGINT NULL,',
  '  big_unsigned BIGINT UNSIGNED NULL,',
  '  flt FLOAT NULL,',
  '  dbl DOUBLE NULL,',
  '  note VARCHAR(64) NULL',
  ');',
].join('\n');
const SLICE_TABLE_ROWS = [
  "(1, 0.0000001, 0.100000, 9007199254740991, 18446744073709551615, 0.1, 0.0000001, 'plain-scale')",
  "(2, 0.0000000, 0.000000, -9007199254740991, 0, 0.0, 0.0, '')",
  '(3, -0.300000, -0.300000, 9007199254740992, NULL, -0.3, -0.3, NULL)',
  "(4, 42.500000, 42.500000, -9007199254740992, NULL, NULL, NULL, 'boundary')",
  "(5, NULL, NULL, -9007199254740993, NULL, NULL, NULL, 'null-decimal')",
  "(6, NULL, NULL, -9223372036854775808, NULL, NULL, NULL, 'long-min')",
  "(7, NULL, NULL, 9223372036854775807, NULL, NULL, NULL, 'long-max')",
];

async function prepare(options) {
  // Refuse to orphan ANY residue of a previous run: a second prepare would replace the
  // journal/connection/password files and the previous run's exclusive schema + reader would
  // lose their ownership identity. Only ENOENT counts as missing; an unreadable file is
  // residue, never absence.
  const residual = STATE_FILES.filter(fileExists);
  if (residual.length > 0) {
    console.error(
      JSON.stringify({
        status: 'REFUSED',
        reason:
          'state files from a previous run exist; run cleanup first (or remove them manually after verifying no resources remain)',
        files: residual,
      }),
    );
    exit(1);
  }
  mkdirSync(BUILD_DIR, { recursive: true }); // journal must be flushable from the first owned resource on
  const budget = createDeadline({ durationMs: 180000 });
  const runId = newRunId();
  const schema = `h04_fx_${runId}num`;
  const user = `h04_fx_${runId.slice(0, 12)}num`;
  const owner = createResourceOwner({ container: options.container, budget });
  const journal = createJournalWriter(JOURNAL_FILE, { runId, container: options.container });
  // Resources that succeeded exclusively get journaled (with run/container identity) as they
  // are created; uncertain create outcomes are journaled as UNCERTAIN candidates instead. Any
  // failure after a successful exclusive create releases it immediately (bounded) and persists
  // the outcome, so an abnormal prepare exit never silently strands a slice resource.
  try {
    // A1/A2/A0: every CREATE actually attempted gets a durable journal identity BEFORE any
    // later step can fail. A confirmed create (the admin boundary ran onSuccess, then a
    // post-hoc budget check threw) is still recorded EXCLUSIVE; a collision or uncertain
    // outcome is an UNCERTAIN candidate — zero DROP, identity kept, prepare/cleanup blocked
    // until resolved. A NOT_STARTED outcome (budget precheck rejected the call, or the command
    // could not start) means this CREATE was never attempted: recording a candidate would
    // invent a resource that does not exist, so nothing is journaled and the real budget
    // failure is reported as-is.
    try {
      owner.acquireSchema(schema);
    } catch (createError) {
      if (createError?.outcome !== 'NOT_STARTED')
        journal.record('schema', schema, ownerWasAcquired(owner, schema) ? 'EXCLUSIVE' : 'UNCERTAIN');
      throw createError;
    }
    journal.record('schema', schema); // durable as soon as the exclusive create is confirmed
    fault(options, 'schema');
    const transport = createMysqlTransport({ container: options.container, schema, budget });
    const fixture = await runMysqlFixture(transport.query.bind(transport), transport.execute.bind(transport), schema, {
      budget,
    });
    if (!fixture.ok) throw new Error(`accepted fixture executor reported failure: ${fixture.reason}`);
    fault(options, 'fixture');
    await transport.execute([SLICE_TABLE_DDL], 'create slice table');
    fault(options, 'ddl');
    await transport.execute(
      [
        `INSERT INTO h04_numeric_read (id, dec7, dec6, big_signed, big_unsigned, flt, dbl, note) VALUES\n  ${SLICE_TABLE_ROWS.join(',\n  ')};`,
      ],
      'seed slice rows',
    );
    fault(options, 'dml');
    const password = readReaderSecret(options.container);
    // Phase 1 (exclusive CREATE): the CREATE runs as its own statement batch, so an exit-0
    // result proves THIS run created the account and ownership is journaled immediately,
    // before any later phase can fail. A collision or uncertain CREATE outcome records an
    // UNCERTAIN candidate instead: zero DROP for that name, identity kept for diagnosis.
    try {
      owner.acquire(user, readerCreateSql({ user, exclusive: true }), dropReaderSql(user));
      journal.record('reader', user);
    } catch (createError) {
      // C: a confirmed create (onSuccess ran, then a post-hoc check failed) is NOT UNCERTAIN —
      // it stays EXCLUSIVE and precisely cleanable. Only truly uncertain/collided outcomes are
      // candidates; exceptions are never blanket-upgraded or blanket-downgraded. A NOT_STARTED
      // outcome means the reader CREATE was never attempted: no candidate is invented, while
      // the already-confirmed schema is still released precisely by the catch below.
      if (createError?.outcome !== 'NOT_STARTED')
        journal.record('reader', user, ownerWasAcquired(owner, user) ? 'EXCLUSIVE' : 'UNCERTAIN');
      throw createError;
    }
    // Phase 2 (GRANT): separate bounded statement after the reader is registered EXCLUSIVE,
    // so a GRANT failure still leaves the reader precisely cleanable by the catch below.
    owner.run(readerGrantSql({ user, schema }), `grant-${user}`);
    fault(options, 'reader');
    const { host, port } = dockerPort(options.container);
    writeFileSync(PASSWORD_FILE, password, { mode: 0o600 });
    const connection = {
      container: options.container,
      schema,
      user,
      host,
      port,
      passwordFile: PASSWORD_FILE,
      ownershipFile: JOURNAL_FILE,
    };
    writeFileSync(CONNECTION_FILE, JSON.stringify(connection, null, 2) + '\n');
    const rowCounts = await transport.query(
      'SELECT (SELECT COUNT(*) FROM players) players_rows, (SELECT COUNT(*) FROM h04_numeric_read) slice_rows',
    );
    console.log(JSON.stringify({ status: 'PREPARED', schema, user, host, port, ...rowCounts[0] }));
  } catch (error) {
    // Bounded, precise cleanup of what THIS process exclusively created so far; every DROP
    // outcome is persisted to the journal immediately. UNCERTAIN candidates and uncertain
    // outcomes are never dropped; unresolved identity keeps the journal + local secret files
    // on disk for diagnosis instead of pretending the state is clean.
    const releases = [];
    if (isOwnedReader(user) && ownerWasAcquired(owner, user)) releases.push(persistRelease(journal, owner, user));
    if (isOwnedSchema(schema) && ownerWasAcquired(owner, schema)) releases.push(persistRelease(journal, owner, schema));
    const unresolved = journal.unresolved();
    if (unresolved.length > 0) {
      console.error(
        JSON.stringify({ status: 'FAILED', mode: 'prepare', error: error.message, releases, retained: unresolved }),
      );
      exit(1); // journal stays on disk: resources may still exist and must remain diagnosable
    }
    // Every resource this run touched is provably gone; only now remove local state files.
    // Removal obeys the same rules as cleanup: ENOENT-only absence, journal last, errors kept.
    const local = removeLocalState();
    console.error(
      JSON.stringify({
        status: 'FAILED',
        mode: 'prepare',
        error: error.message,
        releases,
        ...(local.failures.length > 0 ? { localErrors: local.failures, journal: JOURNAL_FILE } : {}),
      }),
    );
    exit(1);
  }
}

function removeLocalFiles(files) {
  // Only ENOENT means already-absent; permission/lock/other removal errors are reported so the
  // caller keeps the journal and never claims a convergence it did not achieve. Credential
  // contents are never read or printed here — only the path and the error code.
  const removed = [];
  const failures = [];
  for (const file of files) {
    try {
      rmSync(file);
      removed.push(file);
    } catch (error) {
      if (error?.code !== 'ENOENT') failures.push({ file, error: error?.code ?? error.message });
    }
  }
  return { removed, failures };
}

function removeLocalState() {
  // Local secret/state files first, the journal LAST: while anything is unremoved the journal
  // stays on disk as the recovery record (already-RELEASED entries drive a zero-DROP retry).
  const result = removeLocalFiles([CONNECTION_FILE, PASSWORD_FILE]);
  if (result.failures.length === 0) {
    try {
      if (removeJournal(JOURNAL_FILE)) result.removed.push(JOURNAL_FILE);
    } catch (error) {
      result.failures.push({ file: JOURNAL_FILE, error: error?.code ?? error.message });
    }
  }
  return result;
}

function persistRelease(journal, owner, name) {
  const record = owner.release(name);
  if (journal.has(name)) {
    if (record.status === 'CLEANED') journal.markReleased(name);
    else if (record.status === 'UNKNOWN') journal.markReleaseUnknown(name, record.reason ?? record.status);
    else journal.markReleaseFailed(name, record.reason ?? record.status);
  }
  return record;
}

function ownerWasAcquired(owner, name) {
  // The owner's report lists retained (owned-but-not-yet-released) names; adopt/acquire both
  // register there. Anything not acquired must never be released.
  return owner.report().retained.includes(name);
}

function fileExists(path) {
  // Only ENOENT means missing; an unreadable or otherwise inaccessible file is residue that
  // must block/refuse, never be treated as absent.
  try {
    statSync(path);
    return true;
  } catch (error) {
    return error?.code === 'ENOENT' ? false : true;
  }
}

async function cleanup() {
  // Idempotent ONLY when every slice state file is truly absent. Any residue (journal,
  // connection, password — readable or not) requires an explicit, ownership-verified decision.
  if (!STATE_FILES.some(fileExists)) {
    console.log(JSON.stringify({ status: 'NOTHING_TO_CLEAN', reason: 'no slice state files exist' }));
    return;
  }
  // The v2 journal is the self-sufficient recovery source (run/container/resources/create and
  // release results), so a missing or corrupt connection descriptor does not strand resources.
  let connection = null;
  if (fileExists(CONNECTION_FILE)) {
    try {
      connection = JSON.parse(readFileSync(CONNECTION_FILE, 'utf8'));
      if (
        !isOwnedSchema(connection?.schema) ||
        !isOwnedReader(connection?.user) ||
        typeof connection?.container !== 'string'
      )
        throw new Error('connection does not name slice-owned resources');
    } catch (error) {
      connection = { corrupt: error.message };
    }
  }
  let recovery;
  try {
    recovery = createJournalOwner({
      journalPath: JOURNAL_FILE,
      container: connection && !connection.corrupt ? connection.container : undefined,
    });
  } catch (error) {
    // Journal missing/legacy/invalid: ownership is not verifiable, so NOTHING is dropped and
    // nothing is reported clean. Best-effort candidate identities stay visible for diagnosis;
    // every local state file is kept.
    const candidates = new Set(journalCandidateNames(JOURNAL_FILE));
    if (connection && !connection.corrupt) {
      candidates.add(connection.user);
      candidates.add(connection.schema);
    }
    console.error(
      JSON.stringify({
        status: 'REFUSED',
        reason: `ownership not verifiable: ${error.message}`,
        retainedCandidates: [...candidates],
      }),
    );
    exit(1);
  }
  if (connection && !connection.corrupt) {
    // A valid connection descriptor must agree with the journal on the resource set; a
    // mismatch (stale/partial/tampered state) refuses cleanup rather than dropping.
    const names = new Set(recovery.journal.resources.map((entry) => entry.name));
    if (!names.has(connection.user) || !names.has(connection.schema)) {
      console.error(JSON.stringify({ status: 'REFUSED', reason: 'journal does not cover the connection resources' }));
      exit(1);
    }
  }
  // Resources first, local files after. Only PENDING EXCLUSIVE records are released (reverse
  // creation order); each outcome is persisted immediately, so a retry round never re-issues
  // a DROP that already succeeded (a later same-named foreign resource is never touched).
  // UNKNOWN releases are not adopted at all: their identity and diagnostics stay on disk for
  // human review, never re-DROPed automatically in this or a later process.
  const releases = [...recovery.pending].reverse().map((entry) => {
    const record = recovery.owner.release(entry.name);
    recovery.persistRelease(record);
    return record;
  });
  const failed = releases.filter((record) => record.status !== 'CLEANED');
  const uncertainCandidates = recovery.uncertain.map((entry) => entry.name);
  const unknownReleases = recovery.unknown.map((entry) => entry.name);
  if (failed.length > 0 || uncertainCandidates.length > 0 || unknownReleases.length > 0) {
    // Failed releases keep their PENDING identity; uncertain candidates and UNKNOWN releases
    // are never dropped.
    console.error(
      JSON.stringify({ status: 'RETAINED', releases, uncertainCandidates, unknownReleases, journal: JOURNAL_FILE }),
    );
    exit(1); // keep connection + journal + password files for diagnosis; never report CLEANED
  }
  // Every journaled resource is provably handled; only now remove local credentials and state.
  // Non-ENOENT removal errors are RETAINED (journal kept) — a retry round only deletes the
  // remaining local state and never re-DROPs already-RELEASED resources.
  const local = removeLocalState();
  if (local.failures.length > 0) {
    console.error(JSON.stringify({ status: 'RETAINED', releases, localErrors: local.failures, journal: JOURNAL_FILE }));
    exit(1);
  }
  console.log(
    JSON.stringify({
      status: 'CLEANED',
      released: releases.map((r) => ({
        name: r.name,
        status: r.status,
        ms: r.ms,
        ...(r.late ? { late: r.late } : {}),
      })),
      skippedReleased: recovery.released.map((entry) => entry.name),
      removedFiles: local.removed,
    }),
  );
}

const options = parseArgs(argv.slice(2));
try {
  if (options.mode === 'prepare') await prepare(options);
  else await cleanup(options);
} catch (error) {
  console.error(JSON.stringify({ status: 'FAILED', mode: options.mode, error: error.message }));
  exit(1);
}
