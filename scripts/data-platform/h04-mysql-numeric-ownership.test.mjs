// H04-MYSQL-NUMERIC-READ / R2+R3 — cross-process ownership ledger tests (controlled doubles, no database).
// Proves unregistered / colliding / uncertain resources are never dropped, the journal only
// accepts strictly identified slice resources with run/container identity, legacy journals are
// refused with diagnostics, persisted release results make retries idempotent, and a
// journal-loaded owner really issues exactly the recorded DROPs in a later process.
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { createResourceOwner, dropReaderSql, isOwnedSchema, isOwnedReader } from './mysql-fixture-resources.mjs';
import { createJournalOwner, createJournalWriter, journalCandidateNames } from './h04-mysql-numeric-ownership.mjs';

const ownedSchemaName = (hex = 'ab12cd34ef56ab12cd34') => `h04_fx_${hex}num`;
const ownedReaderName = (hex = 'ab12cd34ef56') => `h04_fx_${hex}num`;
const identity = { runId: 'ab12cd34ef56ab12cd34', container: 'stub' };
const writerIn = (journalPath) => createJournalWriter(journalPath, identity);

test('CLEANUP-01a: journal loader refuses to drop unregistered, colliding or foreign resources', () => {
  const dir = mkdtempSync(join(tmpdir(), 'h04own-'));
  try {
    const journalPath = join(dir, 'ownership.json');
    const writer = writerIn(journalPath);
    writer.record('schema', ownedSchemaName());
    writer.record('reader', ownedReaderName());

    // A tampered journal naming a foreign resource must be rejected at load, before any DROP.
    const tampered = JSON.parse(readFileSync(journalPath, 'utf8'));
    tampered.resources[1] = { kind: 'reader', name: 'gm_reader', createStatus: 'EXCLUSIVE', releaseStatus: 'PENDING' };
    writeFileSync(join(dir, 'tampered.json'), JSON.stringify(tampered));
    assert.throws(() => createJournalOwner({ journalPath: join(dir, 'tampered.json') }), /not a slice resource/);

    // Non-exclusive create status is rejected too (ownership not exclusively ours).
    const shared = JSON.parse(readFileSync(journalPath, 'utf8'));
    shared.resources[0].createStatus = 'IF_NOT_EXISTS';
    writeFileSync(join(dir, 'shared.json'), JSON.stringify(shared));
    assert.throws(
      () => createJournalOwner({ journalPath: join(dir, 'shared.json') }),
      /unknown ownership journal create status/,
    );

    // A legacy v1 journal lacks run/container identity: refused, never auto-DROP, but its
    // candidate names stay extractable for diagnostics.
    const legacy = {
      version: 1,
      resources: [{ version: 1, kind: 'schema', name: ownedSchemaName(), createStatus: 'EXCLUSIVE' }],
    };
    writeFileSync(join(dir, 'legacy.json'), JSON.stringify(legacy));
    assert.throws(
      () => createJournalOwner({ journalPath: join(dir, 'legacy.json') }),
      /unsupported ownership journal version: 1/,
    );
    assert.deepEqual(journalCandidateNames(join(dir, 'legacy.json')), [ownedSchemaName()]);

    // Strict slice name patterns: system/business schemas and shared accounts are not slice
    // resources, and neither are accepted-fixture run schemas (underscore + scenario word).
    assert.equal(isOwnedSchema('gmweb'), false);
    assert.equal(isOwnedSchema('game'), false);
    assert.equal(isOwnedSchema('mysql'), false);
    assert.equal(isOwnedSchema('h04_fx_ab12cd34ef56ab12cd34_basic'), false); // accepted-fixture schema
    assert.equal(isOwnedSchema('h04_fx_ab12cd34ef56ab12cd34_num'), false); // underscore breaks the slice shape
    assert.equal(isOwnedReader('gm_reader'), false);
    assert.equal(isOwnedReader('h04_fx_ab12cd34ef56ab12cd34num'), false); // slice schema name is not a reader
    assert.equal(isOwnedSchema(ownedSchemaName()), true);
    assert.equal(isOwnedReader(ownedReaderName()), true);
    assert.throws(() => dropReaderSql('gm_reader'));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('CLEANUP-01b: release of a not-owned name never issues a DROP (NOT_OWNED)', () => {
  const drops = [];
  const admin = (container, sql, label) => {
    if (/DROP/i.test(sql)) drops.push({ sql, label });
    return {};
  };
  const owner = createResourceOwner({ container: 'stub', budget: createDeadline({ durationMs: 30000 }), admin });
  // A perfectly slice-shaped name that was never registered must still be refused.
  const result = owner.release(ownedReaderName('feedfacebeef'));
  assert.equal(result.status, 'NOT_OWNED');
  assert.equal(drops.length, 0);
});

test('CLEANUP-01c: journal-loaded owner issues exactly the recorded DROPs (cross-process handoff)', () => {
  const dir = mkdtempSync(join(tmpdir(), 'h04own-'));
  try {
    const schema = ownedSchemaName();
    const reader = ownedReaderName();
    const journalPath = join(dir, 'ownership.json');
    const writer = writerIn(journalPath);
    writer.record('schema', schema);
    writer.record('reader', reader);

    // Simulate the LATER cleanup process: a fresh owner seeded ONLY from the journal, with an
    // observing admin double. The handoff data alone must drive exactly the recorded DROPs.
    const executed = [];
    const admin = (container, sql, label, { onSuccess } = {}) => {
      executed.push({ sql, label });
      onSuccess?.();
      return {};
    };
    const { owner, persistRelease, journal } = createJournalOwner({
      journalPath,
      budget: createDeadline({ durationMs: 30000 }),
      admin,
    });
    assert.equal(journal.container, 'stub');
    assert.equal(journal.runId, identity.runId);
    const readerRelease = owner.release(reader);
    persistRelease(readerRelease);
    const schemaRelease = owner.release(schema);
    persistRelease(schemaRelease);
    assert.equal(readerRelease.status, 'CLEANED');
    assert.equal(schemaRelease.status, 'CLEANED');
    assert.equal(executed.length, 2);
    assert.match(executed[0].sql, new RegExp(`DROP USER IF EXISTS \\\`${reader}\\\``));
    assert.match(executed[1].sql, new RegExp(`DROP SCHEMA ${schema};`));
    // Repeating the release (idempotent) issues no further DROP.
    assert.equal(owner.release(schema).status, 'NOT_OWNED');
    assert.equal(executed.length, 2);

    // Persisted release results survive into the NEXT process: a reloaded journal adopts
    // nothing, so a retry round issues zero DROPs and recognizes the run as complete.
    const reloaded = createJournalOwner({ journalPath, admin });
    assert.equal(reloaded.pending.length, 0);
    assert.deepEqual(reloaded.released.map((entry) => entry.name).sort(), [reader, schema].sort());
    assert.equal(reloaded.uncertain.length, 0);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('CLEANUP-01d: uncertain acquire outcome is recorded, never dropped, and reported', () => {
  const drops = [];
  const admin = (container, sql) => {
    if (/DROP/i.test(sql)) drops.push(sql);
    // R5: uncertainty is declared by the boundary's real UNKNOWN outcome, not by message text;
    // a NOT_STARTED rejection would not be a resource candidate at all.
    if (/CREATE SCHEMA/i.test(sql))
      throw Object.assign(new Error('acquire-thing: timed out; resource outcome may be uncertain'), {
        outcome: 'UNKNOWN',
      });
    return {};
  };
  const owner = createResourceOwner({ container: 'stub', budget: createDeadline({ durationMs: 30000 }), admin });
  assert.throws(() => owner.acquireSchema(ownedSchemaName()));
  const report = owner.report();
  assert.deepEqual(report.uncertain, [ownedSchemaName()]);
  assert.equal(drops.length, 0); // uncertain outcome must NOT be dropped
  assert.equal(owner.release(ownedSchemaName()).status, 'NOT_OWNED'); // and cannot be released
});

test('CLEANUP-01e: UNCERTAIN candidates are journaled, never adopted, and survive reload', () => {
  const dir = mkdtempSync(join(tmpdir(), 'h04own-'));
  try {
    const journalPath = join(dir, 'ownership.json');
    const writer = writerIn(journalPath);
    const reader = ownedReaderName();
    writer.record('reader', reader, 'UNCERTAIN'); // collision or uncertain CREATE outcome
    assert.equal(writer.unresolved().length, 1);

    const drops = [];
    const admin = (container, sql, label, { onSuccess } = {}) => {
      if (/DROP/i.test(sql)) drops.push(sql);
      onSuccess?.();
      return {};
    };
    const recovery = createJournalOwner({ journalPath, admin });
    assert.equal(recovery.pending.length, 0);
    assert.deepEqual(
      recovery.uncertain.map((entry) => entry.name),
      [reader],
    );
    assert.equal(drops.length, 0); // zero DROP for uncertain candidates, even after reload
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('CLEANUP-01f: writer persists release failures and identity for diagnosis', () => {
  const dir = mkdtempSync(join(tmpdir(), 'h04own-'));
  try {
    const journalPath = join(dir, 'ownership.json');
    const writer = writerIn(journalPath);
    const schema = ownedSchemaName();
    writer.record('schema', schema);
    writer.markReleaseFailed(schema, 'cleanup-x: timed out; resource outcome may be uncertain');
    const onDisk = JSON.parse(readFileSync(journalPath, 'utf8'));
    assert.equal(onDisk.resources[0].releaseStatus, 'PENDING');
    assert.match(onDisk.resources[0].releaseError, /uncertain/);
    assert.equal(writer.unresolved().length, 1);
    writer.markReleased(schema);
    assert.equal(writer.unresolved().length, 0);
    // A failed-then-released entry must not stay marked with its old error.
    assert.equal(JSON.parse(readFileSync(journalPath, 'utf8')).resources[0].releaseError, undefined);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('CLEANUP-01g: UNKNOWN release keeps identity and diagnostics, is never adopted, reloads as unknown', () => {
  const dir = mkdtempSync(join(tmpdir(), 'h04own-'));
  try {
    const journalPath = join(dir, 'ownership.json');
    const writer = writerIn(journalPath);
    const reader = ownedReaderName();
    writer.record('reader', reader);
    writer.markReleaseUnknown(reader, 'cleanup-x: timed out; resource outcome may be uncertain');
    const onDisk = JSON.parse(readFileSync(journalPath, 'utf8'));
    assert.equal(onDisk.version, 3);
    assert.equal(onDisk.resources[0].releaseStatus, 'UNKNOWN');
    assert.match(onDisk.resources[0].releaseError, /timed out/);
    assert.equal(writer.unresolved().length, 1);

    // Reload: the UNKNOWN entry is surfaced for diagnosis, never adopted into the pending
    // release set, and an observing admin double confirms zero DROPs are issued.
    const drops = [];
    const admin = (container, sql, label, { onSuccess } = {}) => {
      if (/DROP/i.test(sql)) drops.push(sql);
      onSuccess?.();
      return {};
    };
    const recovery = createJournalOwner({ journalPath, admin });
    assert.equal(recovery.pending.length, 0);
    assert.deepEqual(
      recovery.unknown.map((entry) => entry.name),
      [reader],
    );
    assert.deepEqual(
      recovery.released.map((entry) => entry.name),
      [],
    );
    assert.equal(drops.length, 0);
    assert.equal(recovery.owner.release(reader).status, 'NOT_OWNED');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
