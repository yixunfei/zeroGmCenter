import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { URL } from 'node:url';
import { chromium } from 'playwright-core';

const fixtureRows = [
  { name: 'Alice', score: 12 },
  { name: 'Alice', score: 25 },
];

async function loadConfig(path) {
  assert.ok(path, 'Usage: npm run qa:export-approval -- <isolated-fixture.json>');
  const config = JSON.parse(await readFile(path, 'utf8'));
  const url = new URL(config.baseUrl);
  assert.equal(url.href, `http://127.0.0.1:${url.port}/`, 'Expected a loopback test application with an explicit port');
  assert.ok(url.port, 'Use the isolated application port');
  assert.ok(config.browserExecutable, 'Provide a Chromium or Chrome executable');
  const { port, schema, username, passwordFile } = config.source ?? {};
  assert.ok(Number.isInteger(port) && port > 0 && port <= 65535, 'Invalid test MySQL port');
  assert.match(schema, /^h20_browser_[a-zA-Z0-9_]+$/);
  const readSecret = async (file) => (await readFile(resolve(dirname(path), file), 'utf8')).trim();
  return {
    base: url.origin,
    executablePath: config.browserExecutable,
    requester: { username: config.requester.username, password: await readSecret(config.requester.passwordFile) },
    source: { port, schema, username, password: await readSecret(passwordFile) },
  };
}

function client(base, token) {
  return async (path, { method = 'GET', body, expectedStatus } = {}) => {
    const response = await fetch(base + '/api' + path, {
      method,
      headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(15_000),
      redirect: 'error',
    });
    if (expectedStatus !== undefined) {
      assert.equal(response.status, expectedStatus, `${method} ${path}`);
      return;
    }
    assert.ok(response.ok, `${method} ${path}: HTTP ${response.status}`);
    const json = await response.json();
    assert.notEqual(json.success, false, `${method} ${path} failed`);
    return json.data;
  };
}

async function prepareFixture(api, source, reviewer, runId) {
  const name = `H20 browser fixture ${runId}`;
  const post = (path, body) => api(path, { method: 'POST', body });
  await post('/users', { ...reviewer, role: 'ADMIN' });
  const game = await post('/admin/platform/games', { gameKey: `h20_browser_${runId}`, name });
  const connection = await post('/data-platform/connections', {
    name,
    enabled: true,
    version: 0,
    password: source.password,
    settings: {
      databaseType: 'MYSQL',
      host: '127.0.0.1',
      port: source.port,
      databaseName: source.schema,
      username: source.username,
      tls: false,
      allowPublicKeyRetrieval: true,
      timeoutSeconds: 5,
    },
  });
  assert.equal(
    (await post(`/data-platform/connections/${connection.id}/test`)).success,
    true,
    'MySQL connection check',
  );
  const fields = await api(
    `/data-platform/connections/${connection.id}/fields?namespace=${source.schema}&object=players`,
  );
  const dataset = await post('/data-platform/datasets', {
    gameId: game.id,
    key: `h20_players_${runId}`,
    name,
    fields,
    version: 0,
  });
  const binding = await post('/data-platform/bindings', {
    datasetId: dataset.id,
    dataSourceId: connection.id,
    name,
    namespace: source.schema,
    object: 'players',
    mapping: fields.map((field) => ({ logical: field.name, physical: field.name })),
    fixedFilters: [],
    scopeColumns: [],
    distribution: 'DEDICATED_OBJECT',
    enabled: true,
    version: 0,
  });
  await post('/data-platform/routes', {
    datasetId: dataset.id,
    bindingId: binding.id,
    name,
    scope: { selectors: {} },
    priority: 100,
    enabled: true,
    version: 0,
  });
  await post('/data-platform/questions', {
    name,
    description: 'Synthetic browser acceptance fixture',
    datasetId: dataset.id,
    visibility: 'PRIVATE',
    version: 0,
    definition: {
      context: { environmentId: null, regionKey: null, channelKey: null, zoneId: null },
      fields: ['name', 'score'],
      filters: [{ field: 'name', operator: 'EQ', value: 'Alice' }],
      sort: [{ field: 'score', descending: false }],
      limit: 20,
    },
  });
  return { gameId: game.id, name };
}

async function openSession(browser, base, credentials) {
  const context = await browser.newContext({ acceptDownloads: true });
  await context.route('**/*', (route) =>
    route
      .request()
      .url()
      .startsWith(base + '/')
      ? route.continue()
      : route.abort(),
  );
  const page = await context.newPage();
  page.setDefaultTimeout(12_000);
  await page.goto(base + '/login');
  await page.locator('input[name=username]').fill(credentials.username);
  await page.locator('input[name=password]').fill(credentials.password);
  await page.getByRole('button', { name: '登录工作台' }).click();
  await page.waitForURL((url) => url.pathname !== '/login');
  return page;
}

async function submit(owner, base, fixture, api, format) {
  await owner.goto(base + '/queries');
  await owner.getByLabel('选择游戏', { exact: true }).selectOption(String(fixture.gameId));
  await owner.getByRole('button', { name: '查询库', exact: true }).click();
  await owner.getByRole('button', { name: new RegExp(fixture.name) }).click();
  const panel = owner.getByRole('region', { name: '完整导出与定时计划' });
  await panel.getByRole('combobox', { name: '导出格式' }).selectOption(format);
  await panel.getByRole('button', { name: '导出完整结果', exact: true }).click();
  const notice = panel.getByRole('status').filter({ hasText: '等待审批' });
  await notice.waitFor();
  const id = Number((await notice.innerText()).match(/#(\d+)/)?.[1]);
  assert.ok(Number.isSafeInteger(id) && id > 0);
  const detail = await api(`/data-platform/jobs/${id}`);
  assert.equal(detail.approval?.state, 'PENDING');
  assert.equal(detail.approval?.format, format);
  assert.match(detail.approval.fingerprint, /^[a-f0-9]{64}$/);
  await api(`/data-platform/jobs/${id}/approve`, {
    method: 'POST',
    body: { approvalFingerprint: detail.approval.fingerprint },
    expectedStatus: 403,
  });
  return id;
}

async function decide(page, base, fixture, api, id, action) {
  await page.goto(base + '/export-approvals');
  const row = page.getByRole('row').filter({ hasText: fixture.name });
  await row.getByRole('button', { name: '查看详情' }).click();
  const drawer = page.getByRole('region', { name: '导出审批详情' });
  await drawer.getByText(/值已隐藏/).waitFor();
  assert.ok(!(await drawer.innerText()).includes('Alice'), 'Unscoped review exposed the filter value');
  await drawer.getByRole('button', { name: action, exact: true }).click();
  await drawer.getByRole('button', { name: `确认${action}`, exact: true }).click();
  await page
    .getByRole('status')
    .filter({ hasText: `已${action}导出申请` })
    .waitFor();
  await row.waitFor({ state: 'detached' });
  const detail = await api(`/data-platform/jobs/${id}`);
  assert.equal(detail.approval?.state, action === '通过' ? 'APPROVED' : 'REJECTED');
  return detail;
}

async function checkDownload(owner, api, id, format) {
  const deadline = Date.now() + 35_000;
  let job;
  do {
    job = await api(`/data-platform/jobs/${id}`);
    if (['SUCCEEDED', 'FAILED'].includes(job.status)) break;
    await delay(400);
  } while (Date.now() < deadline);
  assert.equal(job.status, 'SUCCEEDED', `Worker did not complete ${format} export`);
  await owner.getByRole('button', { name: '导出与计划', exact: true }).click();
  const card = owner.getByRole('article').filter({ hasText: new RegExp(`任务 #${id}(?!\\d)`) });
  const [download] = await Promise.all([
    owner.waitForEvent('download'),
    card.getByRole('button', { name: `下载 ${format}`, exact: true }).click(),
  ]);
  assert.equal(download.suggestedFilename(), `dataset-export-${id}.${format.toLowerCase()}`);
  const body = await readFile(await download.path(), 'utf8');
  if (format === 'JSON') {
    assert.deepEqual(JSON.parse(body), fixtureRows);
  } else {
    const [header, ...lines] = body.trim().split(/\r?\n/);
    assert.match(header, /name.*score/i);
    assert.deepEqual(
      lines.map((line) => line.replaceAll('"', '')),
      ['Alice,12', 'Alice,25'],
    );
  }
}

const config = await loadConfig(process.argv[2]);
const runId = randomBytes(4).toString('hex');
const reviewer = { username: `h20_reviewer_${runId}`, password: 'Ab1!' + randomBytes(24).toString('hex') };
let browser;
let stage = 'fixture';
try {
  const { token } = await client(config.base)('/auth/login', { method: 'POST', body: config.requester });
  const api = client(config.base, token);
  const fixture = await prepareFixture(api, config.source, reviewer, runId);
  stage = 'browser login';
  browser = await chromium.launch({ executablePath: config.executablePath, headless: true });
  const owner = await openSession(browser, config.base, config.requester);
  const approver = await openSession(browser, config.base, reviewer);
  for (const format of ['CSV', 'JSON']) {
    stage = `${format} submission`;
    const id = await submit(owner, config.base, fixture, api, format);
    stage = `${format} decision`;
    await decide(approver, config.base, fixture, api, id, '通过');
    stage = `${format} download`;
    await checkDownload(owner, api, id, format);
    console.log(`${format}: submission, self-review denial, redacted review, worker and download passed`);
  }
  stage = 'rejection';
  const id = await submit(owner, config.base, fixture, api, 'JSON');
  const rejected = await decide(approver, config.base, fixture, api, id, '拒绝');
  assert.equal(rejected.status, 'FAILED');
  console.log('Rejection: browser decision and persisted state passed');
} catch (error) {
  const message = [config.requester.password, config.source.password, reviewer.password].reduce(
    (result, password) => (password ? result.replaceAll(password, '[redacted]') : result),
    String(error.message),
  );
  console.error(`Failed at ${stage}: ${message}`);
  process.exitCode = 1;
} finally {
  await browser?.close();
}
