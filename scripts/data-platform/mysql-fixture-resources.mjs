import { randomBytes } from 'node:crypto';
import { adminSql, createScenarioSchemaSql, dropScenarioSchemaSql } from './mysql-fixture-env.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { validateTemporarySchema } from './mysql-fixture-policy.mjs';

export const newRunId = () => randomBytes(10).toString('hex');
export const scenarioSchema = (runId, name) => validateTemporarySchema(`h04_fx_${runId}_${name.split('-')[0]}`);

// H04-MYSQL-NUMERIC-READ / R2: strict identification of slice-owned resources. Ownership may
// only be recorded (and later released) for names that are unambiguously temporary slice
// resources; anything else must be refused before a DROP is ever composed. The numeric-read
// slice composes schema = h04_fx_<20-hex>num and reader = h04_fx_<12-hex>num (no underscore
// before the num suffix), which cleanly excludes accepted-fixture run schemas
// (h04_fx_<20-hex>_<scenario-word>) as well as every shared business resource.
export const isOwnedSchema = (name) =>
  typeof name === 'string' && /^h04_fx_[a-z0-9]{20}num$/.test(name) && name.length <= 64;
export const isOwnedReader = (name) => typeof name === 'string' && /^h04_fx_[a-z0-9]{12}num$/.test(name);
export const dropReaderSql = (user) => {
  if (!isOwnedReader(user)) throw new Error('not an owned slice reader');
  return `DROP USER IF EXISTS \`${user}\`;`;
};

export function createResourceOwner({ container, budget, admin = adminSql, cleanupMs = 30000 }) {
  const owned = new Map();
  const uncertain = [];
  const cleanup = [];
  let remainingCleanupMs = cleanupMs;
  const acquire = (name, createSql, dropSql) => {
    if (owned.has(name)) throw new Error('resource already registered');
    try {
      admin(container, createSql, `acquire-${name}`, { budget, onSuccess: () => owned.set(name, dropSql) });
    } catch (error) {
      // Only the boundary's UNKNOWN outcome (dispatched, unconfirmed) makes a name uncertain;
      // NOT_STARTED rejections never attempted the CREATE and are not resource candidates.
      if (error?.outcome === 'UNKNOWN') uncertain.push(name);
      throw error;
    }
  };
  const release = (name) => {
    if (!owned.has(name)) return { name, status: 'NOT_OWNED' };
    const start = budget.now();
    const record = { name, status: 'FAILED' };
    // Set ONLY by the admin boundary's onSuccess (the database confirmed the DROP). A later
    // budget-check failure must not turn this back into a droppable PENDING.
    let confirmed = false;
    try {
      if (remainingCleanupMs <= 0) throw new Error('cleanup budget exhausted');
      const cleanupBudget = createDeadline({ now: budget.now, durationMs: Math.min(10000, remainingCleanupMs) });
      admin(container, owned.get(name), `cleanup-${name}`, {
        budget: cleanupBudget,
        onSuccess: () => {
          confirmed = true;
          owned.delete(name);
        },
      });
      record.status = 'CLEANED';
    } catch (error) {
      if (confirmed) {
        // The DROP side effect is confirmed; only the post-hoc deadline check failed. Report
        // the release as done (persisted RELEASED by callers) and keep the late error as a
        // diagnostic instead of resurrecting a PENDING that could re-DROP a foreign same name.
        record.status = 'CLEANED';
        record.late = error.message;
      } else if (error?.outcome === 'UNKNOWN') {
        // The DROP was dispatched but no success acknowledgement arrived (timeout, non-zero
        // exit): the server-side outcome is unknown. Persisted UNKNOWN, so the name never
        // regains automatic exclusive-release rights in this or a later process.
        record.status = 'UNKNOWN';
        record.reason = error.message;
      } else {
        // Provably not executed (budget precheck rejected the call, or the command could not
        // start): a retryable FAILED/PENDING. Unclassified boundary failures (injected doubles
        // without an outcome) keep the same retryable treatment.
        record.reason = error.message;
      }
    }
    record.ms = budget.now() - start;
    remainingCleanupMs -= record.ms;
    cleanup.push(record);
    return record;
  };
  return {
    acquire,
    release,
    // H04-MYSQL-NUMERIC-READ / R3: run a bounded admin statement that does not change ownership
    // (e.g. GRANT after the exclusive CREATE was already registered). Goes through the same
    // injected admin boundary as acquire/release so controlled doubles observe it identically.
    run(sql, label) {
      admin(container, sql, label, { budget });
    },
    // H04-MYSQL-NUMERIC-READ / R2: adopt resources recorded by a prior prepare process in the
    // cross-process ownership journal. The caller must have validated the record (kind + strict
    // name + exclusive create) before adopting; adopted entries release exactly like acquired
    // ones, reusing the same 30s bounded cleanup path.
    adopt(name, dropSql) {
      if (owned.has(name)) throw new Error('resource already registered');
      owned.set(name, dropSql);
    },
    acquireSchema(schema) {
      acquire(schema, createScenarioSchemaSql(schema), dropScenarioSchemaSql(schema));
    },
    report: () => ({ cleanup, retained: [...owned.keys()], uncertain, remainingCleanupMs }),
  };
}
