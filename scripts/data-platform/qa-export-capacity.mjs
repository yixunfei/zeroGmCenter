import assert from 'node:assert/strict';
import { createHash, randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { TextDecoderStream } from 'node:stream/web';
import { setTimeout as delay } from 'node:timers/promises';
import { URL } from 'node:url';

const million = 1_000_000;
const fixturePath = process.argv[2];
assert.ok(fixturePath, 'Usage: npm run qa:export-capacity -- <isolated-fixture.json>');
const fixture = JSON.parse(await readFile(fixturePath, 'utf8'));
const supportedCases = [100_000, million, million + 1];
const cases = fixture.cases ?? supportedCases;
assert.ok(Array.isArray(cases) && cases.length > 0 && cases.every((rows) => supportedCases.includes(rows)));
assert.equal(new Set(cases).size, cases.length, 'Run each capacity case once per fixture');
const url = new URL(fixture.baseUrl);
assert.ok(url.port && url.href === `http://127.0.0.1:${url.port}/`, 'Use a loopback QA instance');
assert.ok(Number.isSafeInteger(fixture.gameId) && fixture.gameId > 0);
assert.ok(Number.isSafeInteger(fixture.datasetId) && fixture.datasetId > 0);
assert.notEqual(fixture.owner.username, fixture.reviewer.username);

async function http(path, { token, method = 'GET', body, timeout = 15_000 } = {}) {
  return fetch(`${url.origin}/api${path}`, {
    method,
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
    redirect: 'error',
    signal: AbortSignal.timeout(timeout),
  });
}

async function json(path, options) {
  const response = await http(path, options);
  assert.ok(response.ok, `${options?.method ?? 'GET'} ${path}: HTTP ${response.status}`);
  const envelope = await response.json();
  assert.notEqual(envelope.success, false, `${path} returned a failure`);
  return envelope.data;
}

async function login(account) {
  const password = (await readFile(resolve(dirname(fixturePath), account.passwordFile), 'utf8')).trim();
  return (await json('/auth/login', { method: 'POST', body: { username: account.username, password } })).token;
}

async function quotaUsed(owner) {
  const quotas = await json('/admin/platform/quotas', { token: owner });
  const quota = quotas.find((item) => item.quotaKey === 'export_rows_per_day');
  assert.ok(quota?.enforced, 'Enable the daily row quota in the isolated QA tenant');
  const value = Number(quota.usedValue);
  assert.ok(Number.isSafeInteger(value) && value >= 0, 'Invalid daily quota usage');
  return value;
}

async function verifyCsv(response, expected) {
  assert.ok(response.ok && response.body, `Download returned HTTP ${response.status}`);
  const hash = createHash('sha256');
  let remainder = '';
  let row = -1;
  for await (const chunk of response.body.pipeThrough(new TextDecoderStream())) {
    const lines = (remainder + chunk).split('\n');
    remainder = lines.pop();
    for (const line of lines) {
      const expectedLine = row < 0 ? '"id","name"\r' : `"${row + 1}","Load-${row + 1}"\r`;
      assert.equal(line, expectedLine, `Unexpected CSV line ${row + 2}`);
      hash.update(line).update('\n');
      row++;
    }
  }
  assert.equal(remainder, '');
  assert.equal(row, expected, 'Downloaded row count');
  return hash.digest('hex');
}

async function submit(owner, reviewer, requested, cap) {
  const definition = {
    context: { environmentId: null, regionKey: null, channelKey: null, zoneId: null },
    fields: ['id', 'name'],
    filters: [{ field: 'id', operator: 'LTE', value: requested }],
    sort: [{ field: 'id', descending: false }],
    limit: 200,
  };
  const question = await json('/data-platform/questions', {
    token: owner,
    method: 'POST',
    body: {
      datasetId: fixture.datasetId,
      name: `H09 capacity ${requested} ${randomUUID()}`,
      visibility: 'PRIVATE',
      version: 0,
      definition,
    },
  });
  const accepted = await json(`/data-platform/questions/${question.id}/exports`, {
    token: owner,
    method: 'POST',
    body: { version: question.version, requestKey: randomUUID(), format: 'CSV', requestedMaxRows: cap },
  });
  assert.equal(accepted.approvalState, 'PENDING');
  const path = `/data-platform/jobs/${accepted.id}`;
  const { approval } = await json(path, { token: reviewer });
  assert.equal(approval.allowedMaxRows, cap, 'Frozen row budget');
  assert.match(approval.fingerprint, /^[a-f0-9]{64}$/);
  const approved = await json(`${path}/approve`, {
    token: reviewer,
    method: 'POST',
    body: { approvalFingerprint: approval.fingerprint },
  });
  assert.equal(approved.approvalState, 'APPROVED');
  return path;
}

async function runCase(owner, reviewer, requested, cap) {
  const before = await quotaUsed(owner);
  const start = performance.now();
  const path = await submit(owner, reviewer, requested, cap);
  const approvedAt = performance.now();
  let ownerLoginAt = approvedAt;
  console.log(JSON.stringify({ stage: 'approved', requested, cap, path }));
  let result;
  do {
    await delay(1_000);
    if (performance.now() - ownerLoginAt >= 300_000) {
      owner = await login(fixture.owner);
      ownerLoginAt = performance.now();
    }
    result = await json(path, { token: owner });
    assert.ok(performance.now() - approvedAt < 1_860_000, 'Export exceeded the QA observation window');
  } while (result.status === 'QUEUED' || result.status === 'RUNNING');
  const completedAt = performance.now();
  const succeeded = requested <= cap;
  const download = await http(`${path}/content`, { token: owner, timeout: 120_000 });
  let csvWithoutBomSha256;
  if (succeeded) {
    assert.equal(result.status, 'SUCCEEDED', result.failure ?? 'Export did not complete');
    assert.equal(result.rowCount, requested);
    csvWithoutBomSha256 = await verifyCsv(download, requested);
  } else {
    assert.equal(result.status, 'FAILED');
    assert.match(result.failure, /预算/);
    assert.ok(!download.ok, 'Overflow made an artifact available');
    await download.body?.cancel();
  }
  const quotaDelta = (await quotaUsed(owner)) - before;
  assert.equal(quotaDelta, succeeded ? requested : 0, 'Daily quota settlement');
  console.log(
    JSON.stringify({
      jobId: result.id,
      requested,
      cap,
      status: result.status,
      rows: result.rowCount,
      bytes: result.byteCount,
      quotaDelta,
      approvalMs: Math.round(approvedAt - start),
      workerAndPollMs: Math.round(completedAt - approvedAt),
      downloadAndCheckMs: Math.round(performance.now() - completedAt),
      csvWithoutBomSha256,
    }),
  );
}

const owner = await login(fixture.owner);
const datasets = await json(`/data-platform/datasets?gameId=${fixture.gameId}`, { token: owner });
assert.match(datasets.find((item) => item.id === fixture.datasetId)?.key ?? '', /^h09_capacity_/);
for (const rows of cases) {
  await runCase(await login(fixture.owner), await login(fixture.reviewer), rows, Math.min(rows, million));
}
