import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { setTimeout as delay } from 'node:timers/promises';
import { URL } from 'node:url';

const fixturePath = process.argv[2];
assert.ok(fixturePath, 'Usage: npm run qa:h09-mixed -- <isolated-fixture.json>');
const fixture = JSON.parse(await readFile(fixturePath, 'utf8'));
const nodes = fixture.nodes.map(({ baseUrl, cacheLogFile }) => {
  const url = new URL(baseUrl);
  assert.ok(url.port && url.href === `http://127.0.0.1:${url.port}/`, 'Use loopback QA instances');
  return { origin: url.origin, cacheLogFile: resolve(dirname(fixturePath), cacheLogFile) };
});
const [primary, peer] = nodes;
assert.equal(nodes.length, 2);
assert.notEqual(primary.origin, peer.origin);
const { gameId, datasetIds, exportRows, owner, reviewer, readers, probe } = fixture;
const accounts = [owner, reviewer, ...readers, probe];
assert.equal(readers.length, 6);
assert.equal(new Set(accounts.map(({ username }) => username)).size, accounts.length);
assert.equal(datasetIds.length, 5);
assert.equal(new Set(datasetIds).size, 5);
assert.ok([gameId, ...datasetIds].every((id) => Number.isSafeInteger(id) && id > 0));
assert.ok(Number.isSafeInteger(exportRows) && exportRows >= 75_000 && exportRows <= 100_000);

const definition = {
  context: { environmentId: null, regionKey: null, channelKey: null, zoneId: null },
  fields: ['id', 'name'],
  filters: [],
  sort: [{ field: 'id', descending: false }],
  limit: 20,
};
const held = [];
let jobPath;
let ownerToken;
let finished = false;

async function api(node, path, { token, method = 'GET', body, status = 200 } = {}) {
  const response = await fetch(`${node.origin}/api${path}`, {
    method,
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
    redirect: 'error',
    signal: AbortSignal.timeout(15_000),
  });
  assert.equal(response.status, status, `${method} ${path} on ${node.origin}`);
  const envelope = await response.json();
  assert.equal(envelope.success, status < 400, `${method} ${path}`);
  return status < 400 ? envelope.data : envelope.message;
}

async function login(account) {
  const password = (await readFile(resolve(dirname(fixturePath), account.passwordFile), 'utf8')).trim();
  const { token } = await api(primary, '/auth/login', {
    method: 'POST',
    body: { username: account.username, password },
  });
  assert.ok(token);
  return token;
}

async function waitJob(until, windowMs) {
  const end = performance.now() + windowMs;
  do {
    const job = await api(peer, jobPath, { token: ownerToken });
    if (until(job)) return job;
    assert.ok(!['FAILED', 'CANCELLED', 'SUCCEEDED'].includes(job.status), `Unexpected job status ${job.status}`);
    await delay(500);
  } while (performance.now() < end);
  assert.fail('Timed out waiting for the isolated export');
}

async function open(node, datasetId, token, status = 200) {
  const result = await api(node, `/data-platform/read/${datasetId}/sessions`, {
    method: 'POST',
    body: definition,
    token,
    status,
  });
  if (status === 409) {
    assert.match(result, /查询与导出并发达到上限/);
    return;
  }
  const session = { node, token, cursor: result.cursor };
  assert.ok(session.cursor);
  held.push(session);
  assert.equal(result.batch.hasMore, true);
  assert.equal(result.batch.rows.length, definition.limit);
  return session;
}

async function close(session) {
  await api(session.node, `/data-platform/sessions/${session.cursor}`, { method: 'DELETE', token: session.token });
  held.splice(held.indexOf(session), 1);
}

function p95(samples) {
  const ordered = [...samples].sort((a, b) => a - b);
  return Number(ordered[Math.ceil(0.95 * ordered.length) - 1].toFixed(1));
}

async function burst(call) {
  const samples = await Promise.all(
    Array.from({ length: 20 }, async (_, index) => {
      const start = performance.now();
      await call(nodes[index % nodes.length]);
      return performance.now() - start;
    }),
  );
  return p95(samples);
}

async function cacheHits(node) {
  const log = await readFile(node.cacheLogFile, 'utf8');
  return [...log.matchAll(/\bPREVIEW_CACHE_HIT\b/g)].length;
}

async function measure(question, datasetId) {
  const list = async (node) => {
    const page = await api(node, `/data-platform/questions?gameId=${gameId}`, { token: ownerToken });
    assert.ok(
      page.items.some(({ id }) => id === question.id),
      'Saved question missing from list',
    );
  };
  const preview = async (node, refresh) => {
    const result = await api(node, `/data-platform/read/${datasetId}/preview?refresh=${refresh}`, {
      method: 'POST',
      body: definition,
      token: ownerToken,
    });
    assert.equal(result.rows.length, definition.limit);
    assert.equal(Number(result.rows[0].id), 1);
    assert.equal(result.rows[0].name, 'Load-1');
    assert.ok(Number.isFinite(result.elapsedMs) && result.elapsedMs >= 0);
    return result.elapsedMs;
  };
  await Promise.all(nodes.map(list));
  const listP95Ms = await burst(list);
  const uncachedPreviewByNode = await Promise.all(
    nodes.map(async (node) => {
      const started = performance.now();
      const dataAccessMs = await preview(node, true);
      const totalMs = Number((performance.now() - started).toFixed(1));
      return { totalMs, dataAccessMs, outsideDataAccessMs: Number((totalMs - dataAccessMs).toFixed(1)) };
    }),
  );
  const hitsBefore = await Promise.all(nodes.map(cacheHits));
  const cacheP95Ms = await burst((node) => preview(node, false));
  const cacheHitsByNode = (await Promise.all(nodes.map(cacheHits))).map((count, index) => count - hitsBefore[index]);
  assert.deepEqual(cacheHitsByNode, [10, 10], 'Both nodes must log every measured cache hit');
  return { listP95Ms, cacheP95Ms, uncachedPreviewByNode, cacheHitsByNode };
}

async function run() {
  const tokens = await Promise.all(accounts.map(login));
  ownerToken = tokens[0];
  const reviewerToken = tokens[1];
  const readerTokens = tokens.slice(2, -1);
  const probeToken = tokens.at(-1);
  const datasets = await api(primary, `/data-platform/datasets?gameId=${gameId}`, { token: ownerToken });
  for (const id of datasetIds) {
    assert.match(datasets.find((dataset) => dataset.id === id)?.key ?? '', /^h09_mix_/, 'Use a synthetic H09 dataset');
  }
  const exportDataset = datasetIds.at(-1);
  const question = await api(primary, '/data-platform/questions', {
    token: ownerToken,
    method: 'POST',
    body: {
      datasetId: exportDataset,
      name: `H09 mixed ${randomUUID()}`,
      visibility: 'PRIVATE',
      version: 0,
      definition: { ...definition, filters: [{ field: 'id', operator: 'LTE', value: exportRows }] },
    },
  });

  const startedAt = performance.now();
  const accepted = await api(primary, `/data-platform/questions/${question.id}/exports`, {
    token: ownerToken,
    method: 'POST',
    body: { version: question.version, requestKey: randomUUID(), format: 'CSV', requestedMaxRows: exportRows },
  });
  const handleMs = Number((performance.now() - startedAt).toFixed(1));
  assert.ok(Number.isSafeInteger(accepted.id) && accepted.id > 0);
  jobPath = `/data-platform/jobs/${accepted.id}`;
  assert.equal(accepted.approvalState, 'PENDING');
  const { approval } = await api(peer, jobPath, { token: reviewerToken });
  assert.equal(approval.allowedMaxRows, exportRows);
  assert.match(approval.fingerprint, /^[a-f0-9]{64}$/);
  const approved = await api(peer, `${jobPath}/approve`, {
    token: reviewerToken,
    method: 'POST',
    body: { approvalFingerprint: approval.fingerprint },
  });
  assert.equal(approved.approvalState, 'APPROVED');
  await waitJob((job) => job.status === 'RUNNING' && job.rowCount > 0, 45_000);

  for (let index = 0; index < 23; index++) {
    await open(nodes[index % 2], datasetIds[Math.floor(index / 2) % 4], readerTokens[Math.floor(index / 4)]);
  }
  await open(peer, exportDataset, probeToken, 409);
  await close(held[0]);
  await open(peer, exportDataset, probeToken);
  await open(primary, exportDataset, readerTokens[0], 409);
  assert.equal(held.length, 23);

  const performanceResult = await measure(question, exportDataset);
  assert.equal((await api(peer, jobPath, { token: ownerToken })).status, 'RUNNING');
  await open(primary, exportDataset, readerTokens[0], 409);
  console.log(JSON.stringify({ stage: 'mixed', cursors: 23, runningExports: 1, handleMs, ...performanceResult }));
  for (const session of [...held]) await close(session);
  await close(await open(primary, exportDataset, probeToken));

  const job = await waitJob((current) => current.status === 'SUCCEEDED', 600_000);
  finished = true;
  assert.equal(job.rowCount, exportRows);
  assert.equal(job.attempts, 1);
  console.log(JSON.stringify({ stage: 'finished', rowCount: job.rowCount, attempts: job.attempts }));
  assert.ok(handleMs <= 2_000, 'Job handle exceeded 2 seconds');
  assert.ok(performanceResult.listP95Ms <= 1_000, 'Indexed list P95 exceeded 1 second');
  assert.ok(performanceResult.cacheP95Ms <= 300, 'Cache-hit P95 exceeded 300 milliseconds');
}

try {
  await run();
} finally {
  const cleanup = [...held].map(close);
  if (jobPath && !finished) cleanup.push(api(primary, `${jobPath}/cancel`, { token: ownerToken, method: 'POST' }));
  for (const result of await Promise.allSettled(cleanup)) {
    if (result.status === 'rejected') {
      console.error(`Fixture cleanup failed: ${result.reason.message}`);
      process.exitCode = 1;
    }
  }
}
