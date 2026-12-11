// H04-MYSQL-NUMERIC-READ / R2+R3+R5 — cross-process ownership ledger for the numeric-read slice.
// A prepare process records its run identity, container and every resource it touched in a
// journal file next to the connection descriptor, distinguishing the CREATE result
// (EXCLUSIVE = provably created by this run; UNCERTAIN = collision or uncertain outcome, never
// dropped) and the persisted RELEASE result (PENDING = provably not executed and retryable;
// RELEASED = drop confirmed by the database; UNKNOWN = dispatched without a success
// acknowledgement — identity and diagnostics are kept, but the name never regains automatic
// exclusive-release rights). A later cleanup process loads the journal alone (no connection
// descriptor required) and releases exactly the pending EXCLUSIVE records, persisting each
// DROP outcome immediately so a retry round only re-attempts what is still provably pending.
// Journals whose version predates the UNKNOWN distinction (v1/v2) lack the information needed
// to judge release retryability: they are refused with diagnostics — never auto-DROP, never
// silently adopted, never overwritten. Unknown or uncertain records are never upgraded to
// EXCLUSIVE. The DROP SQL is rebuilt from the recorded strict resource name through the same
// policy/SQL builders used at creation time, so a tampered journal cannot smuggle arbitrary SQL.
import { readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { dropScenarioSchemaSql } from './mysql-fixture-env.mjs';
import { createResourceOwner, dropReaderSql, isOwnedReader, isOwnedSchema } from './mysql-fixture-resources.mjs';

export const LEDGER_VERSION = 3;
const CREATE_STATUSES = ['EXCLUSIVE', 'UNCERTAIN'];
const RELEASE_STATUSES = ['PENDING', 'RELEASED', 'UNKNOWN', 'NONE'];

const parse = (text) => {
  const journal = JSON.parse(text);
  // Legacy (v1) journals lack run/container identity: refuse automatic DROP, keep diagnostics.
  if (journal?.version !== LEDGER_VERSION || !Array.isArray(journal.resources))
    throw new Error(`unsupported ownership journal version: ${journal?.version ?? 'unknown'}`);
  if (typeof journal.runId !== 'string' || journal.runId.length === 0)
    throw new Error('ownership journal is missing the run identity');
  if (typeof journal.container !== 'string' || journal.container.length === 0)
    throw new Error('ownership journal is missing the container identity');
  for (const entry of journal.resources) validateEntry(entry);
  return journal;
};

function validateEntry(entry) {
  if (!entry || typeof entry !== 'object') throw new Error('invalid ownership journal entry');
  const { kind, name, createStatus, releaseStatus } = entry;
  if (kind !== 'schema' && kind !== 'reader') throw new Error('invalid ownership journal kind');
  if (typeof name !== 'string' || name.length === 0) throw new Error('invalid ownership journal name');
  // Unknown create results are rejected outright — never silently upgraded to EXCLUSIVE.
  if (!CREATE_STATUSES.includes(createStatus))
    throw new Error(`unknown ownership journal create status: ${createStatus}`);
  if (!RELEASE_STATUSES.includes(releaseStatus))
    throw new Error(`unknown ownership journal release status: ${releaseStatus}`);
  if (createStatus === 'EXCLUSIVE' && releaseStatus === 'NONE')
    throw new Error('exclusive ownership journal entry is missing its release state');
  if (createStatus === 'UNCERTAIN' && releaseStatus !== 'NONE')
    throw new Error('uncertain ownership journal entry must never carry a release state');
  // An UNKNOWN release must carry its stage/outcome diagnostic: without it the record cannot
  // be reviewed by a human, and it never regains automatic drop eligibility anyway.
  if (releaseStatus === 'UNKNOWN' && typeof entry.releaseError !== 'string')
    throw new Error('unknown release entry is missing its outcome diagnostic');
  // Strict identification: the recorded name must still be a legal slice resource name of
  // its kind. A journal that names a foreign resource is rejected before any DROP.
  if (kind === 'schema' && !isOwnedSchema(name))
    throw new Error(`journal schema name is not a slice resource: ${name}`);
  if (kind === 'reader' && !isOwnedReader(name))
    throw new Error(`journal reader name is not a slice resource: ${name}`);
}

/**
 * Load a journal written by a previous prepare process and return a resource owner whose
 * `owned` map is pre-seeded from the journal's PENDING EXCLUSIVE records only, so `release`
 * executes exactly the recorded DROPs (rebuilt from strict names). Already-RELEASED entries
 * are skipped (idempotent retry; a later same-named foreign resource is never touched),
 * UNCERTAIN candidates are surfaced for diagnosis but never adopted, and UNKNOWN releases
 * keep their identity and diagnostics without ever regaining automatic drop eligibility.
 * `container`, when given, must match the journal's recorded container identity.
 */
export function createJournalOwner({ journalPath, container, budget = createDeadline({ durationMs: 30000 }), admin }) {
  const journal = parse(readFileSync(journalPath, 'utf8'));
  if (container !== undefined && container !== journal.container)
    throw new Error(`journal container ${journal.container} does not match connection container ${container}`);
  const owner = createResourceOwner({ container: journal.container, budget, admin });
  const pending = [];
  for (const entry of journal.resources) {
    if (entry.createStatus === 'EXCLUSIVE' && entry.releaseStatus === 'PENDING') {
      owner.adopt(entry.name, entry.kind === 'schema' ? dropScenarioSchemaSql(entry.name) : dropReaderSql(entry.name));
      pending.push(entry);
    }
  }
  const persist = () => writeFileSync(journalPath, JSON.stringify(journal, null, 2) + '\n', { mode: 0o600 });
  return {
    owner,
    journal,
    pending,
    uncertain: journal.resources.filter((entry) => entry.createStatus !== 'EXCLUSIVE'),
    released: journal.resources.filter((entry) => entry.releaseStatus === 'RELEASED'),
    // Releases whose outcome is unknown: retained for diagnosis, never re-adopted for DROP.
    unknown: journal.resources.filter((entry) => entry.releaseStatus === 'UNKNOWN'),
    /** Persist a release outcome immediately, so a retry round never re-issues a done DROP. */
    persistRelease(record) {
      const entry = journal.resources.find((item) => item.name === record.name);
      if (!entry) return;
      if (record.status === 'CLEANED') {
        entry.releaseStatus = 'RELEASED';
        delete entry.releaseError;
      } else if (record.status === 'UNKNOWN') {
        // The DROP was dispatched without a success acknowledgement: persist the unknown
        // outcome with its stage/result diagnostic so the identity stays reviewable but is
        // never re-adopted for an automatic DROP in this or a later process.
        entry.releaseStatus = 'UNKNOWN';
        entry.releaseError = String(record.reason ?? record.status).slice(0, 200);
      } else {
        entry.releaseError = String(record.reason ?? record.status).slice(0, 200);
      }
      persist();
    },
  };
}

/** Writer used by the prepare process: durable records for every resource this run touched. */
export function createJournalWriter(journalPath, { runId, container }) {
  if (typeof runId !== 'string' || runId.length === 0) throw new Error('journal run identity required');
  if (typeof container !== 'string' || container.length === 0) throw new Error('journal container identity required');
  const resources = [];
  const flush = () =>
    writeFileSync(
      journalPath,
      JSON.stringify({ version: LEDGER_VERSION, runId, container, resources }, null, 2) + '\n',
      { mode: 0o600 },
    );
  const find = (name) => resources.find((item) => item.name === name);
  const record = (kind, name, createStatus = 'EXCLUSIVE') => {
    if (kind !== 'schema' && kind !== 'reader') throw new Error('invalid journal kind');
    if (!CREATE_STATUSES.includes(createStatus)) throw new Error(`invalid create status: ${createStatus}`);
    if (kind === 'schema' && !isOwnedSchema(name)) throw new Error(`not a slice schema: ${name}`);
    if (kind === 'reader' && !isOwnedReader(name)) throw new Error(`not a slice reader: ${name}`);
    if (find(name)) throw new Error('journal already has this resource');
    resources.push({ kind, name, createStatus, releaseStatus: createStatus === 'EXCLUSIVE' ? 'PENDING' : 'NONE' });
    flush(); // persist ownership as soon as it exists, before any later stage can fail
  };
  const mark = (name, apply) => {
    const entry = find(name);
    if (!entry || entry.createStatus !== 'EXCLUSIVE')
      throw new Error(`cannot mark release of unknown resource: ${name}`);
    apply(entry);
    flush();
  };
  return {
    record,
    flush,
    has: (name) => Boolean(find(name)),
    markReleased: (name) =>
      mark(name, (entry) => {
        entry.releaseStatus = 'RELEASED';
        delete entry.releaseError;
      }),
    markReleaseFailed: (name, reason) =>
      mark(name, (entry) => {
        entry.releaseError = String(reason).slice(0, 200);
      }),
    // Dispatched-but-unconfirmed DROP: the entry keeps EXCLUSIVE ownership identity but loses
    // automatic drop eligibility (UNKNOWN is never adopted by a later cleanup process).
    markReleaseUnknown: (name, reason) =>
      mark(name, (entry) => {
        entry.releaseStatus = 'UNKNOWN';
        entry.releaseError = String(reason).slice(0, 200);
      }),
    /** Entries still needing handling: pending EXCLUSIVE releases or UNCERTAIN candidates. */
    unresolved: () =>
      resources.filter((entry) => entry.createStatus !== 'EXCLUSIVE' || entry.releaseStatus !== 'RELEASED'),
    size: () => resources.length,
  };
}

/**
 * Best-effort candidate identity extraction for diagnostics ONLY (legacy/corrupt journals).
 * The result is never used to compose DROP statements.
 */
export function journalCandidateNames(journalPath) {
  try {
    const parsed = JSON.parse(readFileSync(journalPath, 'utf8'));
    if (!Array.isArray(parsed?.resources)) return [];
    return parsed.resources.map((entry) => entry?.name).filter((name) => typeof name === 'string');
  } catch {
    return [];
  }
}

/**
 * Remove the journal file; used only after every journaled resource has been handled.
 * Only ENOENT counts as already-absent (returns false); permission/lock/other errors throw —
 * the journal is the last recovery record and its removal failure must never be swallowed.
 */
export function removeJournal(journalPath) {
  try {
    rmSync(journalPath);
    return true;
  } catch (error) {
    if (error?.code === 'ENOENT') return false;
    throw error;
  }
}
