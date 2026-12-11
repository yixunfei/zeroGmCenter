import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { setTimeout as delay } from 'node:timers/promises';
import { URL } from 'node:url';

export async function verifyHttpPagination({ owner, reviewer, id, context, request, api, usage }) {
  const post = (token, body) => ({ token, method: 'POST', body });
  const game = await api(
    '/admin/platform/games',
    post(owner, { gameKey: 'r1_http_' + id, name: 'R1 HTTP Pagination' }),
  );
  const rows = Array.from({ length: 5 }, (_, i) => ({ id: 801 + i, name: 'Player-' + (i + 1) }));
  const modes = ['page', 'offset', 'cursor'];
  const faults = new Map();
  const hits = [];
  const budget = {
    itemsField: 'data.rows',
    hasNextField: 'data.more',
    maxRequests: 20,
    maxRows: 100,
    maxBytes: 40000,
    maxDurationMs: 15000,
  };
  const config = {
    page: [
      'httpPagination',
      { ...budget, pageEchoField: 'data.page', pageParam: 'page', pageSizeParam: 'size', pageSize: 2 },
    ],
    offset: [
      'httpOffsetPagination',
      { ...budget, offsetEchoField: 'data.offset', offsetParam: 'offset', limitParam: 'limit', limit: 2 },
    ],
    cursor: [
      'httpCursorPagination',
      { ...budget, nextCursorField: 'data.next', cursorParam: 'cursor', pageSizeParam: 'size', pageSize: 2 },
    ],
  };
  const windows = {
    page: ['page=1&size=2', 'page=2&size=2', 'page=3&size=2'],
    offset: ['offset=0&limit=2', 'offset=2&limit=2', 'offset=4&limit=2'],
    cursor: ['size=2', 'cursor=window-2&size=2', 'cursor=window-4&size=2'],
  };

  const canonical = (query) => query.split('&').sort().join('&');
  function endpoint(req, res) {
    const url = new URL(req.url, 'http://127.0.0.1');
    const mode = url.pathname.slice(1);
    if (!modes.includes(mode) || req.method !== 'GET') {
      res.writeHead(404).end();
      return;
    }
    if (!url.search) {
      res
        .writeHead(200, { 'Content-Type': 'application/json' })
        .end(JSON.stringify({ data: { rows: rows.slice(0, 2) } }));
      return;
    }
    const index = windows[mode].map(canonical).indexOf(canonical(url.search.slice(1)));
    hits.push([mode, index]);
    if (index < 0) {
      res.writeHead(400).end();
      return;
    }
    const fault = faults.get(mode);
    if (fault && index === fault.index && fault.remaining > 0) {
      fault.remaining--;
      if (fault.status) {
        res.writeHead(fault.status, { 'Retry-After': '0' }).end('local fixture response');
        return;
      }
    }
    const more = index < 2;
    const data = { rows: rows.slice(index * 2, index * 2 + 2), more, page: index + 1, offset: index * 2 };
    if (more) data.next = 'window-' + (index + 1) * 2;
    if (fault?.kind === 'repeat' && index === fault.index) data.next = 'window-2';
    if (fault?.kind === 'bad-echo' && index === fault.index) data.offset = 4;
    if (fault?.kind === 'no-end' && index === fault.index) delete data.more;
    res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ data }));
  }
  const server = createServer(endpoint).listen(0, '127.0.0.1');
  await once(server, 'listening');
  const definition = { context, fields: ['id', 'name'], filters: [], sort: [], limit: 2 };
  const extractRequests = (mode, since) =>
    hits
      .slice(since)
      .filter((item) => item[0] === mode)
      .map((item) => item[1]);
  async function setup(connection, mode, protocol) {
    const dataset = await api(
      '/data-platform/datasets',
      post(owner, {
        gameId: game.id,
        key: 'http_' + mode + (protocol ? '_' : '_legacy_') + id,
        name: 'HTTP ' + mode,
        fields: [
          { name: 'id', type: 'INTEGER', nullable: false },
          { name: 'name', type: 'STRING', nullable: false },
        ],
        version: 0,
      }),
    );
    const [key, value] = config[mode];
    const binding = await api(
      '/data-platform/bindings',
      post(owner, {
        datasetId: dataset.id,
        dataSourceId: connection.id,
        name: 'HTTP ' + mode,
        namespace: 'data.rows',
        object: '/' + mode,
        mapping: ['id', 'name'].map((field) => ({ logical: field, physical: field })),
        fixedFilters: [],
        scopeColumns: [],
        distribution: 'DEDICATED_OBJECT',
        enabled: true,
        version: 0,
        ...(protocol ? { [key]: value } : {}),
      }),
    );
    await api(
      '/data-platform/routes',
      post(owner, {
        datasetId: dataset.id,
        bindingId: binding.id,
        name: 'HTTP ' + mode,
        scope: { selectors: {} },
        priority: 100,
        enabled: true,
        version: 0,
      }),
    );
    const question = await api(
      '/data-platform/questions',
      post(owner, {
        datasetId: dataset.id,
        definition,
        name: 'HTTP ' + mode + ' ' + id,
        visibility: 'PRIVATE',
        version: 0,
      }),
    );
    return { dataset, question };
  }
  async function exportJob(question, format) {
    const accepted = await api(
      '/data-platform/questions/' + question.id + '/exports',
      post(owner, {
        version: question.version,
        requestKey: randomUUID(),
        format,
        requestedMaxRows: 10,
        requestedMaxBytes: 10000,
      }),
    );
    assert.equal(accepted.approvalState, 'PENDING');
    const path = '/data-platform/jobs/' + accepted.id;
    const { approval } = await api(path, { token: reviewer });
    const result = await api(path + '/approve', post(reviewer, { approvalFingerprint: approval.fingerprint }));
    assert.equal(result.approvalState, 'APPROVED');
    for (let i = 0; i < 120; i++) {
      const job = await api(path, { token: owner });
      if (!['QUEUED', 'RUNNING'].includes(job.status)) return { job, path };
      await delay(500);
    }
    assert.fail('HTTP export did not reach terminal state');
  }
  try {
    const beforeUsage = await usage(owner);
    const remote = await api(
      '/admin/config/remote-connections',
      post(owner, {
        name: 'R1 HTTP ' + id,
        baseUrl: 'http://127.0.0.1:' + server.address().port,
        authType: 'NONE',
        enabled: true,
      }),
    );
    const connection = await api(
      '/data-platform/connections',
      post(owner, {
        name: 'R1 HTTP ' + id,
        enabled: true,
        version: 0,
        settings: { databaseType: 'HTTP_JSON', remoteConnectionId: remote.id, timeoutSeconds: 5 },
      }),
    );
    const probe = await api('/data-platform/connections/' + connection.id + '/test', post(owner));
    assert.equal(probe.verification, 'CONFIGURATION_ONLY');
    assert.equal(hits.length, 0);
    const legacy = await setup(connection, 'page', false);
    const legacyPath = '/data-platform/read/' + legacy.dataset.id;
    const preview = await api(legacyPath + '/preview', post(owner, definition));
    assert.equal(preview.completeness, 'API_RESPONSE_ONLY');
    assert.deepEqual(preview.rows, rows.slice(0, 2));
    assert.equal((await request(legacyPath + '/sessions', post(owner, definition))).status, 400);
    const unregisteredExport = await request(
      '/data-platform/questions/' + legacy.question.id + '/exports',
      post(owner, {
        version: legacy.question.version,
        requestKey: randomUUID(),
        format: 'CSV',
        requestedMaxRows: 10,
        requestedMaxBytes: 10000,
      }),
    );
    assert.equal(unregisteredExport.status, 400);
    const data = new Map();
    for (const mode of modes) {
      const entry = await setup(connection, mode, true);
      data.set(mode, entry);
      const path = '/data-platform/read/' + entry.dataset.id;
      const start = hits.length;
      let page = await api(path + '/sessions', post(owner, definition));
      const result = [...page.batch.rows];
      while (page.batch.hasMore) {
        page = await api(
          '/data-platform/sessions/' + page.cursor + '/next',
          post(owner, { sequence: page.sequence + 1 }),
        );
        result.push(...page.batch.rows);
      }
      assert.deepEqual(result, rows);
      assert.deepEqual(extractRequests(mode, start), [0, 1, 2]);
      assert.equal(
        (
          await request(
            path + '/preview',
            post(owner, { ...definition, filters: [{ field: 'id', operator: 'EQ', value: 801 }] }),
          )
        ).status,
        400,
      );
      const before = hits.length;
      if (mode === 'offset') faults.set(mode, { index: 1, remaining: 1, status: 429 });
      if (mode === 'cursor') faults.set(mode, { index: 1, remaining: 1, status: 503 });
      const format = mode === 'cursor' ? 'JSON' : 'CSV';
      const { job, path: jobPath } = await exportJob(entry.question, format);
      assert.equal(job.status, 'SUCCEEDED', job.failure ?? 'HTTP worker failed');
      assert.equal(job.rowCount, rows.length);
      assert.deepEqual(extractRequests(mode, before), mode === 'page' ? [0, 1, 2] : [0, 1, 1, 2]);
      const download = await request(jobPath + '/content', { token: owner });
      assert.equal(download.status, 200);
      const artifact = await download.text();
      if (format === 'JSON') assert.deepEqual(JSON.parse(artifact), rows);
      else
        assert.deepEqual(artifact.trim().split(/\r?\n/), [
          '"id","name"',
          ...rows.map((row) => '"' + row.id + '","' + row.name + '"'),
        ]);
      faults.delete(mode);
    }

    const failureCases = [
      ['page', { index: 1, remaining: 1, status: 401 }],
      ['offset', { index: 1, remaining: 0, kind: 'bad-echo' }],
      ['cursor', { index: 1, remaining: 0, kind: 'repeat' }],
      ['page', { index: 2, remaining: 0, kind: 'no-end' }],
    ];
    const failed = [];
    for (const [mode, fault] of failureCases) {
      faults.set(mode, fault);
      const before = hits.length;
      const { job, path } = await exportJob(data.get(mode).question, 'CSV');
      assert.equal(job.status, 'FAILED');
      assert.deepEqual(extractRequests(mode, before), fault.index === 2 ? [0, 1, 2] : [0, 1]);
      const download = await request(path + '/content', { token: owner });
      assert.ok(!download.ok);
      const response = await download.text();
      assert.ok(!response.includes('Player-') && !response.includes('local fixture response'));
      failed.push({
        mode,
        reason: fault.status ?? fault.kind,
        attemptedWindows: fault.index + 1,
        downloadStatus: download.status,
      });
      faults.delete(mode);
    }
    const quotaRows = (await usage(owner)) - beforeUsage;
    assert.equal(quotaRows, 15);
    console.log(
      JSON.stringify({
        stage: 'http-pagination',
        modes,
        previewOnlyVerified: true,
        fullRowsPerMode: rows.length,
        rateLimitAndServiceRetry: true,
        failed,
        quotaRows,
      }),
    );
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}
