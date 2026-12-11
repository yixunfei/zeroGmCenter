import assert from 'node:assert/strict';
import { Buffer } from 'node:buffer';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createServer as createTcpServer } from 'node:net';
import { dirname, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { setTimeout as delay } from 'node:timers/promises';
import { URL, URLSearchParams } from 'node:url';
import { verifyHttpPagination } from './qa-r1-http-pagination.mjs';

const [, , fixturePath, scenario = 'flow'] = process.argv;
assert.ok(
  fixturePath && ['flow', 'faults', 'elastic-deep', 'http-pagination'].includes(scenario),
  'Usage: npm run qa:r1-sources -- <isolated-fixture.json> [flow|faults|elastic-deep|http-pagination]',
);
const fixture = JSON.parse(await readFile(fixturePath, 'utf8'));
const origin = new URL(fixture.baseUrl);
assert.equal(origin.href, `http://127.0.0.1:${origin.port}/`, 'Use a loopback QA instance');
assert.ok(origin.port);
assert.notEqual(fixture.owner.username, fixture.reviewer.username);
const connectionsPath = scenario === 'http-pagination' ? null : resolve(dirname(fixturePath), fixture.connectionsFile);
const sources = connectionsPath ? JSON.parse(await readFile(connectionsPath, 'utf8')) : [];
const types = ['MYSQL', 'MONGODB', 'TIMESCALEDB', 'CLICKHOUSE', 'ELASTICSEARCH'];
if (connectionsPath) {
  assert.deepEqual(sources.map((source) => source.databaseType).sort(), [...types].sort());
  assert.ok(sources.every(({ host, port, username }) => host === '127.0.0.1' && port > 0 && username === 'gm_reader'));
}

const id = randomUUID().slice(0, 8);
const context = { environmentId: null, regionKey: null, channelKey: null, zoneId: null };
const p2 = { field: 'game_key', operator: 'EQ', value: 'p2' };
const fields = ['id', 'name'];
const idSort = [{ field: 'id', descending: false }];
const httpRows = Array.from({ length: 5 }, (_, i) => ({ id: 901 + i, name: `Online-${i + 1}`, balance: i + 1.25 }));
const pagedRequests = [];

async function request(path, { method = 'GET', token, body } = {}) {
  return fetch(`${origin.origin}/api${path}`, {
    method,
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(20_000),
    redirect: 'error',
  });
}

async function api(path, options) {
  const response = await request(path, options);
  const envelope = await response.json().catch(() => null);
  const code = envelope?.error?.code;
  const reportedCode = typeof code === 'string' && /^[A-Z0-9_]{1,80}$/.test(code) ? ` (${code})` : '';
  assert.ok(response.ok, `${options?.method ?? 'GET'} ${path} returned HTTP ${response.status}${reportedCode}`);
  assert.ok(envelope, `${path} did not return JSON`);
  assert.equal(envelope.success, true, path);
  return envelope.data;
}

async function login(account) {
  const password = (await readFile(resolve(dirname(fixturePath), account.passwordFile), 'utf8')).trim();
  const { token } = await api('/auth/login', { method: 'POST', body: { username: account.username, password } });
  assert.ok(token, 'Fixture authentication failed');
  return token;
}

function startOnlineApi() {
  const server = createServer((incoming, response) => {
    const url = new URL(incoming.url, 'http://127.0.0.1');
    if (incoming.method !== 'GET' || url.pathname !== '/players') {
      response.writeHead(404).end();
      return;
    }
    const page = Number(url.searchParams.get('page') ?? 1);
    const pageSize = Number(url.searchParams.get('size') ?? httpRows.length);
    if (
      !Number.isSafeInteger(page) ||
      page < 1 ||
      !Number.isSafeInteger(pageSize) ||
      pageSize < 1 ||
      pageSize > httpRows.length
    ) {
      response.writeHead(400).end();
      return;
    }
    if (url.searchParams.has('page')) pagedRequests.push(page);
    response.writeHead(200, { 'Content-Type': 'application/json' }).end(
      JSON.stringify({
        data: {
          rows: httpRows.slice((page - 1) * pageSize, page * pageSize),
          more: page * pageSize < httpRows.length,
          page,
        },
      }),
    );
  });
  return server.listen(0, '127.0.0.1');
}

function registerConnection(token, name, settings, password) {
  return api('/data-platform/connections', {
    method: 'POST',
    token,
    body: { name: `${name}-${id}`, enabled: true, version: 0, settings, password },
  });
}

async function readPassword(passwordFile) {
  return (await readFile(resolve(dirname(connectionsPath), passwordFile), 'utf8')).trim();
}

async function connections(token, onlinePort) {
  const remote = await api('/admin/config/remote-connections', {
    method: 'POST',
    token,
    body: { name: `R1 online ${id}`, baseUrl: `http://127.0.0.1:${onlinePort}`, authType: 'NONE', enabled: true },
  });
  const remoteSettings = { databaseType: 'HTTP_JSON', remoteConnectionId: remote.id, timeoutSeconds: 10 };
  const result = new Map();
  for (const source of [...sources, { ...remoteSettings, name: 'local-online' }]) {
    const { name, passwordFile, ...settings } = source;
    const password = passwordFile ? await readPassword(passwordFile) : undefined;
    const connection = await registerConnection(token, name, { timeoutSeconds: 10, ...settings }, password);
    const base = `/data-platform/connections/${connection.id}`;
    const probe = await api(`${base}/test`, { method: 'POST', token });
    assert.equal(probe.success, true, settings.databaseType);
    const object =
      settings.databaseType === 'HTTP_JSON'
        ? { namespace: 'data.rows', name: '/players' }
        : (await api(`${base}/objects`, { token })).find((item) => item.name === 'players');
    assert.ok(object, `${settings.databaseType} fixture object not found`);
    result.set(settings.databaseType, {
      connectionId: connection.id,
      namespace: object.namespace,
      object: object.name,
    });
  }
  return result;
}

const connectionFailure = '连接或读取失败，请检查地址、TLS、账号权限和超时设置；原始驱动信息已隐藏';

async function failedProbe(token, path, label) {
  const started = performance.now();
  const result = await api(`${path}/test`, { method: 'POST', token });
  const elapsedMs = Math.round(performance.now() - started);
  assert.ok(
    result.success === false &&
      result.message === connectionFailure &&
      result.serverVersion === '' &&
      result.extensionReady === false &&
      result.verification === 'ENDPOINT',
    `${label}: expected a redacted endpoint failure`,
  );
  const history = await api(`${path}/history`, { token });
  assert.ok(
    history.length === 1 &&
      history[0].success === false &&
      history[0].message === connectionFailure &&
      history[0].verification === 'ENDPOINT',
    `${label}: expected exactly one redacted failed check`,
  );
  return elapsedMs;
}

async function verifyFaults(owner) {
  const sockets = new Set();
  let accepted = 0;
  const silentEndpoint = createTcpServer((socket) => {
    accepted += 1;
    sockets.add(socket);
    socket.on('error', () => socket.destroy());
    socket.once('close', () => sockets.delete(socket));
  });
  silentEndpoint.listen(0, '127.0.0.1');
  await once(silentEndpoint, 'listening');
  try {
    for (const { name, passwordFile, ...settings } of sources) {
      const type = settings.databaseType;
      const wrongPassword = `qa-invalid-${randomUUID()}`;
      const password = await readPassword(passwordFile);
      const connection = await registerConnection(
        owner,
        `${name}-auth`,
        { ...settings, timeoutSeconds: 2 },
        wrongPassword,
      );
      const path = `/data-platform/connections/${connection.id}`;
      const badCredentialsMs = await failedProbe(owner, path, `${type} credentials`);
      const rotated = await api(`${path}/credentials`, {
        method: 'PUT',
        token: owner,
        body: { password, version: connection.version },
      });
      assert.ok(rotated.version === connection.version + 1 && rotated.lastTestSuccess === true, `${type} rotation`);
      const recovered = await api(`${path}/test`, { method: 'POST', token: owner });
      assert.ok(recovered.success === true && recovered.verification === 'ENDPOINT', `${type} recovery`);
      const history = await api(`${path}/history`, { token: owner });
      assert.deepEqual(
        history.map(({ success, configVersion }) => [success, configVersion]),
        [
          [true, rotated.version],
          [true, rotated.version],
          [false, connection.version],
        ],
        `${type} probe and rotation history`,
      );

      const silent = await registerConnection(
        owner,
        `${name}-silent`,
        {
          ...settings,
          timeoutSeconds: 2,
          port: silentEndpoint.address().port,
        },
        password,
      );
      const acceptedBefore = accepted;
      const timeoutMs = await failedProbe(owner, `/data-platform/connections/${silent.id}`, `${type} timeout`);
      assert.ok(accepted > acceptedBefore, `${type} did not connect to the silent endpoint`);
      assert.ok(timeoutMs >= 1_500 && timeoutMs < 12_000, `${type} unexpected timeout duration: ${timeoutMs}ms`);
      console.log(JSON.stringify({ stage: 'driver-faults', type, badCredentialsMs, timeoutMs, recovered: true }));
    }
  } finally {
    const closed = new Promise((resolve, reject) => {
      silentEndpoint.close((failure) => (failure ? reject(failure) : resolve()));
    });
    for (const socket of sockets) socket.destroy();
    await closed;
  }
}

async function discover(token, source, names) {
  const query = new URLSearchParams({ namespace: source.namespace, object: source.object });
  const metadata = await api(`/data-platform/connections/${source.connectionId}/fields?${query}`, { token });
  return names.map((name) => {
    const field = metadata.find((item) => item.name === name);
    assert.ok(field, `Missing fixture field ${name}`);
    return field;
  });
}

function createDataset(token, gameId, key, metadata) {
  return api('/data-platform/datasets', {
    method: 'POST',
    token,
    body: { gameId, key: `r1_${key}_${id}`, name: key, fields: metadata, version: 0 },
  });
}

async function route(token, dataset, source, { regionKey, mapping, fixedFilters = [], httpPagination }) {
  const binding = await api('/data-platform/bindings', {
    method: 'POST',
    token,
    body: {
      datasetId: dataset.id,
      dataSourceId: source.connectionId,
      name: regionKey ?? dataset.name,
      namespace: source.namespace,
      object: source.object,
      mapping,
      fixedFilters,
      scopeColumns: [],
      distribution: 'DEDICATED_OBJECT',
      enabled: true,
      version: 0,
      httpPagination,
    },
  });
  await api('/data-platform/routes', {
    method: 'POST',
    token,
    body: {
      datasetId: dataset.id,
      bindingId: binding.id,
      name: binding.name,
      scope: { selectors: regionKey ? { REGION: { mode: 'EXACT', value: regionKey } } : {} },
      priority: 100,
      enabled: true,
      version: 0,
    },
  });
}

function saveQuery(token, dataset, definition, name) {
  return api('/data-platform/questions', {
    method: 'POST',
    token,
    body: { datasetId: dataset.id, name, definition, visibility: 'PRIVATE', version: 0 },
  });
}

async function verifyDashboard(owner, gameId, byType) {
  const cards = [];
  let onlineDataset;
  for (const [type, source] of byType) {
    const online = type === 'HTTP_JSON';
    const names = online ? ['id', 'name', 'balance'] : ['name', 'balance'];
    const dataset = await createDataset(owner, gameId, type.toLowerCase(), await discover(owner, source, names));
    const httpPagination = online
      ? {
          itemsField: 'data.rows',
          hasNextField: 'data.more',
          pageEchoField: 'data.page',
          pageParam: 'page',
          pageSizeParam: 'size',
          pageSize: 2,
          maxRequests: 5,
          maxRows: 20,
          maxBytes: 8192,
          maxDurationMs: 10_000,
        }
      : undefined;
    await route(owner, dataset, source, {
      mapping: names.map((name) => ({ logical: name, physical: name })),
      fixedFilters: online ? [] : [p2],
      httpPagination,
    });
    const definition = {
      context,
      fields: ['name', 'balance'],
      filters: [],
      sort: online ? [] : [{ field: 'balance', descending: false }],
      limit: 1,
    };
    const preview = await api(`/data-platform/read/${dataset.id}/preview`, {
      method: 'POST',
      token: owner,
      body: definition,
    });
    assert.equal(preview.rows[0].name, online ? 'Online-1' : 'P2-1', type);
    assert.equal(preview.rows.length, 1, type);
    assert.equal(preview.truncated, true, type);
    const saved = await saveQuery(owner, dataset, definition, `R1 ${type}`);
    cards.push({ title: type, questionId: saved.id, visualization: { view: 'table' } });
    if (online) onlineDataset = dataset;
  }
  const dashboard = await api('/data-platform/dashboards', {
    method: 'POST',
    token: owner,
    body: { name: `R1 six sources ${id}`, gameId, visibility: 'PRIVATE', version: 0, cards },
  });
  const refreshed = await api(`/data-platform/dashboards/${dashboard.id}/refresh`, { method: 'POST', token: owner });
  assert.equal(refreshed.gameId, gameId);
  assert.deepEqual(
    refreshed.cards.map((card) => card.status),
    Array(6).fill('OK'),
  );
  assert.deepEqual(
    refreshed.cards.map((card) => card.result.rows[0].name),
    [...Array(5).fill('P2-1'), 'Online-1'],
  );
  console.log(
    JSON.stringify({ stage: 'dashboard', gameId, dashboardId: dashboard.id, sources: [...byType.keys()], cards: 6 }),
  );
  return onlineDataset;
}

async function verifyCrossEngine(owner, gameId, byType, onlineDataset) {
  const mysql = byType.get('MYSQL');
  const timescale = { ...byType.get('TIMESCALEDB'), object: 'r1_players' };
  await discover(owner, timescale, ['player_number', 'label']);
  const dataset = await createDataset(owner, gameId, 'cross_engine', await discover(owner, mysql, fields));
  const paths = [
    { engine: 'MYSQL', regionKey: 'mysql', source: mysql, physical: fields, fixedFilters: [p2], prefix: 'P2-' },
    {
      engine: 'TIMESCALEDB',
      regionKey: 'timescale',
      source: timescale,
      physical: ['player_number', 'label'],
      prefix: 'TS-P2-',
    },
  ];
  const targets = [];
  const queries = [];
  const read = `/data-platform/read/${dataset.id}`;
  for (const path of paths) {
    const { engine, regionKey, source, physical, fixedFilters, prefix } = path;
    await api('/data-platform/dimensions', {
      method: 'POST',
      token: owner,
      body: { gameId, kind: 'REGION', key: regionKey, name: regionKey },
    });
    await route(owner, dataset, source, {
      regionKey,
      mapping: fields.map((logical, i) => ({ logical, physical: physical[i] })),
      fixedFilters,
    });
    const definition = { context: { ...context, regionKey }, fields, filters: [], sort: idSort, limit: 20 };
    const plan = await api(`${read}/plan`, { method: 'POST', token: owner, body: definition });
    assert.equal(plan.sourceType, engine);
    const { routeId, bindingId, versions } = plan.stamp;
    targets.push({ routeId, bindingId, context: definition.context, expectedVersions: versions });
    const saved = await saveQuery(owner, dataset, definition, `R1 cross engine ${engine}`);
    queries.push({ saved, count: 425, firstId: 1001, prefix });
  }
  const combined = await api(`${read}/multi-target/preview`, {
    method: 'POST',
    token: owner,
    body: {
      targets,
      fields,
      filters: [{ field: 'id', operator: 'GTE', value: 1424 }],
      sort: [],
      limit: 20,
      mode: 'UNORDERED',
      dedup: 'NONE',
    },
  });
  assert.deepEqual(combined.rows.map((row) => row.name).sort(), ['P2-424', 'P2-425', 'TS-P2-424', 'TS-P2-425']);
  assert.deepEqual(
    combined.targets.map((target) => target.state),
    ['READ', 'READ'],
  );
  assert.equal(combined.completeness, 'BOUNDED_PREVIEW');
  assert.equal(combined.exportable, false);
  const online = await saveQuery(
    owner,
    onlineDataset,
    { context, fields, filters: [], sort: [], limit: 2 },
    'R1 online export',
  );
  queries.push({ saved: online, count: httpRows.length, firstId: 901, prefix: 'Online-' });
  console.log(
    JSON.stringify({
      stage: 'cross-engine',
      datasetId: dataset.id,
      sources: paths.map(({ engine }) => engine),
      combinedRows: 4,
    }),
  );
  return queries;
}

async function verifyExport(owner, reviewer, { saved, count, firstId, prefix }) {
  const accepted = await api(`/data-platform/questions/${saved.id}/exports`, {
    method: 'POST',
    token: owner,
    body: {
      version: saved.version,
      requestKey: randomUUID(),
      format: 'CSV',
      requestedMaxRows: count,
      requestedMaxBytes: 100_000,
    },
  });
  assert.equal(accepted.approvalState, 'PENDING');
  const path = `/data-platform/jobs/${accepted.id}`;
  const { approval } = await api(path, { token: reviewer });
  assert.equal(approval.allowedMaxRows, count);
  assert.match(approval.fingerprint, /^[a-f0-9]{64}$/);
  const approved = await api(`${path}/approve`, {
    method: 'POST',
    token: reviewer,
    body: { approvalFingerprint: approval.fingerprint },
  });
  assert.equal(approved.approvalState, 'APPROVED');
  let job;
  for (let poll = 0; poll < 120; poll++) {
    job = await api(path, { token: owner });
    if (!['QUEUED', 'RUNNING'].includes(job.status)) break;
    await delay(500);
  }
  assert.equal(job.status, 'SUCCEEDED', `Export ${accepted.id} for ${prefix}: ${job.failure ?? 'no terminal state'}`);
  assert.equal(job.rowCount, count);
  assert.equal(job.attempts, 1);
  const download = await request(`${path}/content`, { token: owner });
  assert.ok(download.ok, `Download ${accepted.id} returned HTTP ${download.status}`);
  const expected = [
    '"id","name"',
    ...Array.from({ length: count }, (_, i) => `"${firstId + i}","${prefix}${i + 1}"`),
    '',
  ];
  assert.deepEqual((await download.text()).split('\r\n'), expected);
  return accepted.id;
}

async function usage(token) {
  const quotas = await api('/admin/platform/quotas', { token });
  const quota = quotas.find((item) => item.quotaKey === 'export_rows_per_day');
  assert.ok(quota?.enforced, 'Enable the daily row quota in the isolated QA tenant');
  return Number(quota.usedValue);
}

function elasticApi(port, username, password) {
  const auth = `Basic ${Buffer.from(`${username}:${password}`).toString('base64')}`;
  return async (method, path, body) => {
    const ndjson = typeof body === 'string';
    const response = await fetch(`http://127.0.0.1:${port}${path}`, {
      method,
      headers: { Authorization: auth, 'Content-Type': ndjson ? 'application/x-ndjson' : 'application/json' },
      body: ndjson ? body : JSON.stringify(body),
      signal: AbortSignal.timeout(15_000),
      redirect: 'error',
    });
    assert.ok(response.ok, `Elasticsearch fixture ${method} ${path} returned HTTP ${response.status}`);
    return response.json();
  };
}

async function prepareElasticFixture() {
  assert.ok(fixture.elasticAdminPasswordFile, 'Provide the isolated Elasticsearch admin password file');
  const adminFile = resolve(dirname(fixturePath), fixture.elasticAdminPasswordFile);
  const { host, port, tls } = sources.find((source) => source.databaseType === 'ELASTICSEARCH');
  const admin = elasticApi(port, 'elastic', (await readFile(adminFile, 'utf8')).trim());
  const index = `r1_deep_${id}`;
  const password = randomUUID().replaceAll('-', '') + randomUUID().replaceAll('-', '');
  await writeFile(resolve(dirname(adminFile), `${index}.txt`), password, { flag: 'wx', mode: 0o600 });

  const rows = Array.from({ length: 12050 }, (_, i) => {
    const playerId = i + 1;
    return {
      id: playerId,
      label: `ES-${playerId}`,
      score: playerId % 31,
      active: playerId % 7 !== 0,
      ...(playerId % 11 ? { seen_at: '2026-04-05T12:34:56.123Z' } : {}),
      ...(playerId % 17 ? { group_key: `group-${playerId % 3}` } : {}),
    };
  });
  await admin('PUT', `/${index}`, {
    settings: { number_of_shards: 2, number_of_replicas: 0, max_result_window: 10000 },
    mappings: {
      properties: {
        id: { type: 'long' },
        label: { type: 'keyword' },
        score: { type: 'integer' },
        active: { type: 'boolean' },
        group_key: { type: 'keyword' },
        seen_at: { type: 'date' },
      },
    },
  });
  for (let offset = 0; offset < rows.length; offset += 1000) {
    const payload = rows
      .slice(offset, offset + 1000)
      .map((row) => `${JSON.stringify({ index: { _id: row.id } })}\n${JSON.stringify(row)}\n`)
      .join('');
    assert.equal((await admin('POST', `/${index}/_bulk`, payload)).errors, false, 'Fixture writes must succeed');
  }
  await admin('POST', `/${index}/_refresh`);
  await admin('PUT', `/_security/role/${index}`, {
    cluster: [],
    indices: [{ names: [index], privileges: ['read', 'view_index_metadata'] }],
  });
  await admin('PUT', `/_security/user/${index}`, { password, roles: [index] });
  const expected = rows
    .filter((row) => row.active)
    .sort((left, right) => right.score - left.score || left.id - right.id);
  return {
    index,
    password,
    admin,
    expected,
    reader: elasticApi(port, index, password),
    settings: {
      databaseType: 'ELASTICSEARCH',
      host,
      port,
      tls,
      username: index,
      databaseName: index,
      timeoutSeconds: 10,
    },
  };
}

async function verifyElasticPages(owner, read, definition, source) {
  let page = await api(`${read}/sessions`, { method: 'POST', token: owner, body: definition });
  const path = `/data-platform/sessions/${page.cursor}`;
  const changed = source.expected.at(-1);
  let offset = 0;
  let pages = 0;
  try {
    await source.admin('POST', `/${source.index}/_update/${changed.id}?refresh=true`, { doc: { label: 'AFTER-PIT' } });
    while (true) {
      const remaining = source.expected.length - offset;
      const amount = Math.min(remaining, 200);
      assert.equal(page.sequence, pages);
      assert.equal(page.batch.rows.length, amount);
      assert.equal(page.returnedRows, offset + amount);
      assert.equal(page.batch.hasMore, remaining > 200);
      for (let index = 0; index < amount; index += 1) {
        const row = page.batch.rows[index];
        const expected = source.expected[offset + index];
        assert.deepEqual(
          [row.id, row.label, row.score, row.group_key ?? null, row.seen_at ?? null],
          [expected.id, expected.label, expected.score, expected.group_key ?? null, expected.seen_at ?? null],
          `Deep-page row ${offset + index + 1}`,
        );
      }
      offset += amount;
      pages += 1;
      if (!page.batch.hasMore) break;
      page = await api(`${path}/next`, { method: 'POST', token: owner, body: { sequence: pages } });
    }
    assert.equal(offset, source.expected.length);
    const current = await api(`${read}/preview`, {
      method: 'POST',
      token: owner,
      body: {
        ...definition,
        filters: [{ field: 'id', operator: 'EQ', value: changed.id }],
      },
    });
    assert.equal(current.rows[0].label, 'AFTER-PIT');
  } finally {
    await api(path, { method: 'DELETE', token: owner });
  }
  console.log(
    JSON.stringify({ stage: 'deep-pit', index: source.index, rows: offset, pages, snapshotStayedStable: true }),
  );
}

async function verifyElasticGroups(owner, read, definition, source) {
  const baseline = await source.reader('POST', `/${source.index}/_search`, {
    query: { term: { active: true } },
    size: 0,
    aggs: {
      grouped: {
        terms: { field: 'group_key', missing: '__missing__', size: 4 },
        aggs: {
          minimum: { min: { field: 'score' } },
          maximum: { max: { field: 'score' } },
        },
      },
    },
  });
  const report = await api(`${read}/preview`, {
    method: 'POST',
    token: owner,
    body: {
      ...definition,
      fields: ['group_key'],
      sort: [],
      aggregation: {
        groups: ['group_key'],
        metrics: [
          { operation: 'COUNT_ROWS', field: null },
          { operation: 'MIN', field: 'score' },
          { operation: 'MAX', field: 'score' },
        ],
      },
    },
  });
  const actual = report.rows
    .map((row) => [row.group_key ?? '__missing__', row.__gm_metric_0, row.__gm_metric_1, row.__gm_metric_2])
    .sort();
  const expected = baseline.aggregations.grouped.buckets
    .map((bucket) => [bucket.key, bucket.doc_count, bucket.minimum.value, bucket.maximum.value])
    .sort();
  assert.equal(expected.length, 4);
  assert.deepEqual(actual, expected);
  console.log(JSON.stringify({ stage: 'group-baseline', groups: expected.length, rows: source.expected.length }));
}

async function verifyElasticClose(owner, read, definition, source) {
  async function contexts() {
    const stats = await source.admin('GET', `/${source.index}/_stats/search`);
    return stats.indices[source.index].total.search.open_contexts;
  }
  assert.equal(await contexts(), 0, 'Completed reads must release point-in-time contexts');
  const opened = await api(`${read}/sessions`, { method: 'POST', token: owner, body: definition });
  const path = `/data-platform/sessions/${opened.cursor}`;
  let contextsOpen;
  try {
    contextsOpen = await contexts();
    assert.ok(opened.batch.hasMore && contextsOpen > 0);
  } finally {
    await api(path, { method: 'DELETE', token: owner });
  }
  const contextsAfter = await contexts();
  assert.equal(contextsAfter, 0);
  const replay = await request(`${path}/next`, { method: 'POST', token: owner, body: { sequence: 1 } });
  const failure = await replay.json();
  assert.equal(replay.status, 409);
  assert.ok(failure.success === false && failure.data == null && failure.error?.code === 'INVALID_STATE');
  console.log(JSON.stringify({ stage: 'pit-close', contextsOpen, contextsAfter, replay: replay.status }));
}

async function verifyElasticDeep(owner) {
  const source = await prepareElasticFixture();
  const counted = await source.reader('POST', `/${source.index}/_count`, { query: { term: { active: true } } });
  assert.equal(counted.count, source.expected.length);
  assert.ok(counted.count > 10000);
  const connection = await registerConnection(owner, 'r1-elastic-deep', source.settings, source.password);
  const probe = await api(`/data-platform/connections/${connection.id}/test`, { method: 'POST', token: owner });
  assert.ok(probe.success && probe.verification === 'ENDPOINT');
  const game = await api('/admin/platform/games', {
    method: 'POST',
    token: owner,
    body: {
      gameKey: `r1_deep_${id}`,
      name: `R1 deep ${id}`,
    },
  });
  const target = { connectionId: connection.id, namespace: '', object: source.index };
  const projection = ['id', 'label', 'score', 'seen_at', 'group_key'];
  const allFields = [...projection, 'active'];
  const dataset = await createDataset(owner, game.id, 'elastic_deep', await discover(owner, target, allFields));
  await route(owner, dataset, target, {
    regionKey: null,
    mapping: allFields.map((field) => ({ logical: field, physical: field })),
  });
  const read = `/data-platform/read/${dataset.id}`;
  const definition = {
    context,
    fields: projection,
    filters: [{ field: 'active', operator: 'EQ', value: true }],
    sort: [{ field: 'score', descending: true }, ...idSort],
    limit: 200,
  };
  await verifyElasticPages(owner, read, definition, source);
  await verifyElasticGroups(owner, read, definition, source);
  await verifyElasticClose(owner, read, definition, source);
}

async function verifyFlow(owner) {
  const online = startOnlineApi();
  await once(online, 'listening');
  try {
    const reviewer = await login(fixture.reviewer);
    const game = await api('/admin/platform/games', {
      method: 'POST',
      token: owner,
      body: { gameKey: `r1_sources_${id}`, name: `R1 sources ${id}` },
    });
    const byType = await connections(owner, online.address().port);
    const onlineDataset = await verifyDashboard(owner, game.id, byType);
    const queries = await verifyCrossEngine(owner, game.id, byType, onlineDataset);
    const before = await usage(owner);
    const jobs = [];
    for (const query of queries) jobs.push(await verifyExport(owner, reviewer, query));
    const quotaDelta = (await usage(owner)) - before;
    assert.equal(quotaDelta, 855);
    assert.deepEqual(pagedRequests, [1, 2, 3]);
    console.log(
      JSON.stringify({ stage: 'exports', jobs, rows: queries.map((query) => query.count), quotaDelta, pagedRequests }),
    );
  } finally {
    online.close();
  }
}

const owner = await login(fixture.owner);
if (scenario === 'faults') await verifyFaults(owner);
else if (scenario === 'elastic-deep') await verifyElasticDeep(owner);
else if (scenario === 'http-pagination') {
  await verifyHttpPagination({ owner, reviewer: await login(fixture.reviewer), id, context, request, api, usage });
} else await verifyFlow(owner);
