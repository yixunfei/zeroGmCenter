import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createCipheriv, createDecipheriv, createHash, randomBytes } from 'node:crypto';
import { createWriteStream } from 'node:fs';
import { copyFile, mkdir, readFile, readdir, writeFile } from 'node:fs/promises';
import { isAbsolute, join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath, URL } from 'node:url';

const descriptor = process.argv[2];
assert.ok(descriptor, 'Usage: node scripts/runbooks/qa-restore.mjs <isolated-docker-fixture.json>');
const config = JSON.parse(await readFile(descriptor, 'utf8'));
assert.match(config.mysqlContainer, /^gmweb-[a-z0-9-]+$/);
for (const key of ['directory', 'rootPasswordFile', 'connectionsFile', 'elasticAdminPasswordFile', 'jar'])
  assert.ok(isAbsolute(config[key]), `${key} requires an absolute fixture path`);
assert.equal(config.localFixture, true, 'This drill requires an explicit local Docker fixture');

const run = randomBytes(5).toString('hex');
const root = join(config.directory, 'restore-' + run);
const secretDirectory = join(root, 'secrets');
await mkdir(root);
await mkdir(secretDirectory);
const serverPort = docker(['port', config.mysqlContainer, '3306/tcp'])
  .toString('utf8')
  .trim()
  .match(/^127\.0\.0\.1:(\d+)$/)?.[1];
assert.ok(serverPort, 'The test MySQL port must bind only to loopback');
const rootPassword = await secret(config.rootPasswordFile);
const appKey = join(secretDirectory, 'app-encryption-key');
const archiveKey = join(secretDirectory, 'archive-encryption-key');
await writeFile(appKey, randomBytes(32).toString('base64'), { flag: 'wx' });
await writeFile(archiveKey, randomBytes(32), { flag: 'wx' });

const source = await provision('source');
const target = await provision('restored');
const owner = await account('drill_owner');
const reviewer = await account('drill_reviewer');
const script = fileURLToPath(new URL('../data-platform/qa-r1-sources.mjs', import.meta.url));
const approvalPolicy = 'r1-six-source-fixture';

function docker(args, input) {
  const result = spawnSync('docker', args, { input, maxBuffer: 80 * 1024 * 1024, timeout: 90000, windowsHide: true });
  assert.equal(result.status, 0, `Docker fixture operation failed (${args[0]})`);
  return result.stdout;
}

function runMySql(shell, schema, sql) {
  return docker(
    [
      'exec',
      '-i',
      config.mysqlContainer,
      'sh',
      '-c',
      'export MYSQL_PWD="$(cat /run/secrets/root_password)"; exec ' + shell,
      'qa-restore',
      schema,
    ],
    sql,
  );
}

async function secret(file) {
  return (await readFile(file, 'utf8')).trim();
}

async function account(username) {
  const passwordFile = join(secretDirectory, username + '.txt');
  await writeFile(passwordFile, 'Drill!a' + randomBytes(24).toString('hex'), { flag: 'wx' });
  return { username, passwordFile };
}

async function provision(label) {
  const output = join(root, label);
  await mkdir(output);
  const schema = `h19_${label}_${run}`;
  const runtime = await account(`restore_${label}_${run}`);
  const password = await secret(runtime.passwordFile);
  runMySql(
    'mysql -uroot --batch',
    '',
    [
      `CREATE DATABASE ${schema};`,
      `CREATE USER '${runtime.username}'@'%' IDENTIFIED BY '${password}';`,
      `GRANT ALL PRIVILEGES ON ${schema}.* TO '${runtime.username}'@'%';`,
      `GRANT SELECT,INSERT,UPDATE,TRIGGER,EXECUTE ON ${schema}.* TO 'gm_identity_def'@'%';`,
    ].join('\n'),
  );
  return { output, schema, runtime, exports: join(output, 'exports') };
}

function start(executable, args, options, logFile) {
  const output = createWriteStream(logFile, { flags: 'wx' });
  const child = spawn(executable, args, { windowsHide: true, ...options });
  child.stdout.pipe(output, { end: false });
  child.stderr.pipe(output, { end: false });
  const closed = new Promise((resolve, reject) => {
    child.once('error', reject);
    child.once('close', resolve);
  }).finally(() => new Promise((resolve) => output.end(resolve)));
  return { child, closed };
}

async function stop(processHandle) {
  if (processHandle.child.exitCode === null && processHandle.child.signalCode === null) processHandle.child.kill();
  await processHandle.closed;
}

async function boot(database, scheduling) {
  const env = {
    ...process.env,
    SPRING_PROFILES_ACTIVE: 'dev',
    SPRING_DATASOURCE_URL: `jdbc:mysql://127.0.0.1:${serverPort}/${database.schema}?sslMode=DISABLED&allowPublicKeyRetrieval=true`,
    SPRING_DATASOURCE_USERNAME: database.runtime.username,
    SPRING_DATASOURCE_PASSWORD: await secret(database.runtime.passwordFile),
    SPRING_FLYWAY_USER: 'root',
    SPRING_FLYWAY_PASSWORD: rootPassword,
    APP_DATA_PLATFORM_ENCRYPTION_KEY: await secret(appKey),
    JWT_SECRET: randomBytes(32).toString('hex'),
    WORKER_SCHEDULING_ENABLED: String(scheduling),
    BOOTSTRAP_ADMIN_ENABLED: String(scheduling),
    BOOTSTRAP_ADMIN_USERNAME: owner.username,
    BOOTSTRAP_ADMIN_PASSWORD: await secret(owner.passwordFile),
    DATA_PLATFORM_EXPORT_DIRECTORY: database.exports,
    DATA_PLATFORM_WORKER_ENABLED: 'true',
    DYNAMIC_API_ALLOW_PRIVATE: 'true',
    EXPORT_APPROVAL_RULES_VERSION: approvalPolicy,
    EXPORT_APPROVAL_APPROVED_TTL_SECONDS: '2400',
  };
  const log = join(database.output, 'app.log');
  const unit = start(
    'java',
    [
      '-Xmx768m',
      '-jar',
      config.jar,
      '--server.address=127.0.0.1',
      '--server.port=0',
      '--app.demo-data.enabled=false',
      '--app.scheduler.enabled=false',
      '--app.scheduler.recovery.enabled=false',
    ],
    { env, cwd: database.output },
    log,
  );
  try {
    const deadline = Date.now() + 90000;
    while (Date.now() < deadline && unit.child.exitCode === null) {
      const data = await readFile(log, 'utf8').catch(() => '');
      const port = data.match(/Tomcat started on port (\d+)/)?.[1];
      if (port && data.includes('Started GmWebApplication')) {
        const origin = `http://127.0.0.1:${port}`;
        const response = await fetch(origin + '/actuator/health', { signal: AbortSignal.timeout(5000) });
        if (response.ok && (await response.json()).status === 'UP') return { ...unit, origin };
      }
      await delay(300);
    }
    throw new Error(`The isolated ${database.schema} application was not ready`);
  } catch (error) {
    await stop(unit);
    throw error;
  }
}

async function request(app, path, { token, body, method = 'GET' } = {}) {
  return fetch(`${app.origin}/api${path}`, {
    method,
    body: body === undefined ? undefined : JSON.stringify(body),
    headers: { 'Content-Type': 'application/json', ...(token && { Authorization: 'Bearer ' + token }) },
    signal: AbortSignal.timeout(20000),
    redirect: 'error',
  });
}

async function api(app, path, options) {
  const response = await request(app, path, options);
  assert.ok(response.ok, `${options?.method ?? 'GET'} ${path} returned ${response.status}`);
  const body = await response.json();
  assert.equal(body.success, true, path);
  return body.data;
}

async function login(app, user) {
  const result = await api(app, '/auth/login', {
    method: 'POST',
    body: { username: user.username, password: await secret(user.passwordFile) },
  });
  assert.ok(result.token);
  return result.token;
}

async function runSourceFixture(app, token) {
  await api(app, '/users', {
    method: 'POST',
    token,
    body: {
      username: reviewer.username,
      password: await secret(reviewer.passwordFile),
      role: 'ADMIN',
    },
  });
  await api(app, '/admin/platform/quotas/export_rows_per_day', {
    method: 'PUT',
    token,
    body: { limit: 20000, enforced: true },
  });
  const fixturePath = join(root, 'source-fixture.json');
  await writeFile(
    fixturePath,
    JSON.stringify(
      {
        baseUrl: app.origin + '/',
        owner,
        reviewer,
        connectionsFile: config.connectionsFile,
        elasticAdminPasswordFile: config.elasticAdminPasswordFile,
      },
      null,
      2,
    ),
    { flag: 'wx' },
  );
  const log = join(root, 'seed.log');
  const child = start(process.execPath, [script, fixturePath, 'flow'], { cwd: source.output }, log);
  assert.equal(await child.closed, 0, 'The five-source seed and export check failed. See seed.log');
  const evidence = (await readFile(log, 'utf8'))
    .split(/\r?\n/)
    .filter((line) => line.startsWith('{'))
    .map((line) => JSON.parse(line));
  const jobId = evidence.find((item) => item.stage === 'exports').jobs[0];
  const gameId = evidence.find((item) => item.stage === 'dashboard').gameId;
  return { gameId, jobId };
}

function hash(bytes) {
  return createHash('sha256').update(bytes).digest('hex');
}

async function download(app, jobId, token) {
  const response = await request(app, `/data-platform/jobs/${jobId}/content`, { token });
  assert.ok(response.ok, `Download ${jobId} returned HTTP ${response.status}`);
  return Buffer.from(await response.arrayBuffer());
}

async function snapshot() {
  const dump = runMySql(
    'mysqldump -uroot --single-transaction --routines --triggers --hex-blob --set-gtid-purged=OFF "$1"',
    source.schema,
  );
  const nonce = randomBytes(12);
  const cipher = createCipheriv('aes-256-gcm', await readFile(archiveKey), nonce);
  const encrypted = Buffer.concat([cipher.update(dump), cipher.final()]);
  const archive = Buffer.concat([nonce, cipher.getAuthTag(), encrypted]);
  const archivePath = join(root, 'platform.sql.aes-gcm');
  await writeFile(archivePath, archive, { flag: 'wx' });
  const artifacts = {};
  const backupArtifacts = join(root, 'artifacts');
  await mkdir(backupArtifacts);
  for (const file of await readdir(source.exports)) {
    if (!/^\d+-[a-f0-9-]{36}\.(csv|json)$/.test(file)) continue;
    await copyFile(join(source.exports, file), join(backupArtifacts, file));
    artifacts[file] = hash(await readFile(join(backupArtifacts, file)));
  }
  assert.ok(Object.keys(artifacts).length > 0, 'The fixture must have private export artifacts');
  const manifest = { archiveSha256: hash(archive), artifacts };
  await writeFile(join(root, 'manifest.json'), JSON.stringify(manifest, null, 2), { flag: 'wx' });
  return { archivePath, backupArtifacts, manifest };
}

async function restore({ archivePath, backupArtifacts, manifest }) {
  const archive = await readFile(archivePath);
  assert.equal(hash(archive), manifest.archiveSha256);
  const decipher = createDecipheriv('aes-256-gcm', await readFile(archiveKey), archive.subarray(0, 12));
  decipher.setAuthTag(archive.subarray(12, 28));
  const sql = Buffer.concat([decipher.update(archive.subarray(28)), decipher.final()]);
  assert.doesNotMatch(
    sql.toString('utf8'),
    /^\s*(USE|CREATE DATABASE)\s/im,
    'The dump must target only the new schema',
  );
  runMySql('mysql -uroot --batch "$1"', target.schema, sql);
  await mkdir(target.exports);
  for (const [file, checksum] of Object.entries(manifest.artifacts)) {
    await copyFile(join(backupArtifacts, file), join(target.exports, file));
    assert.equal(hash(await readFile(join(target.exports, file))), checksum);
  }
}

const sourceApp = await boot(source, true);
let restoredApp;
try {
  const token = await login(sourceApp, owner);
  const { jobId, gameId } = await runSourceFixture(sourceApp, token);
  const exportHash = hash(await download(sourceApp, jobId, token));
  const job = await api(sourceApp, `/data-platform/jobs/${jobId}`, { token });
  const question = await api(sourceApp, `/data-platform/questions/${job.questionId}`, { token });
  const queryPath = `/data-platform/questions/${job.questionId}/run`;
  const query = { method: 'POST', body: { version: question.version } };
  const sourceRows = (await api(sourceApp, queryPath, { token, ...query })).rows;
  assert.ok(sourceRows.length > 0);
  const schedule = await api(sourceApp, '/data-platform/schedules', {
    token,
    method: 'POST',
    body: {
      name: 'Recovery drill export',
      questionId: job.questionId,
      questionVersion: question.version,
      intervalMinutes: 1440,
      enabled: false,
      firstRunAt: new Date(Date.now() + 3600000).toISOString(),
      version: 0,
    },
  });
  const auditBefore = await api(sourceApp, '/audit-logs', { token });
  const checkpoint = auditBefore[0];
  assert.ok(checkpoint?.id);
  const lastConfirmedWrite = Date.now();
  await stop(sourceApp);
  const waitingKey = `restore-worker-${run}`;
  runMySql(
    'mysql -uroot --batch "$1"',
    source.schema,
    `INSERT INTO outbox_events(tenant_id,aggregate_type,aggregate_id,event_type,payload,idempotency_key,status,attempt_count) VALUES(1,'workflow','1','WORKFLOW_STARTED','{}','${waitingKey}','PENDING',0);`,
  );
  const recoveryPoint = Date.now();

  const backup = await snapshot();
  const restoreStarted = Date.now();
  await restore(backup);
  restoredApp = await boot(target, false);
  const expiredSession = await request(restoredApp, '/auth/me', { token });
  assert.equal(expiredSession.status, 401);
  const recoveredToken = await login(restoredApp, owner);
  const recoveredReview = await login(restoredApp, reviewer);
  const denied = await request(restoredApp, `/data-platform/jobs/${jobId}/content`, { token: recoveredReview });
  assert.ok([403, 404].includes(denied.status), 'A non-owner downloaded the private export');
  const restoredConnections = await api(restoredApp, '/data-platform/connections', { token: recoveredToken });
  const types = new Set(['MYSQL', 'MONGODB', 'CLICKHOUSE', 'ELASTICSEARCH', 'TIMESCALEDB']);
  for (const connection of restoredConnections) {
    const type = connection.settings.databaseType;
    if (!types.has(type)) continue;
    const probe = await api(restoredApp, `/data-platform/connections/${connection.id}/test`, {
      token: recoveredToken,
      method: 'POST',
    });
    assert.equal(probe.success, true, type + ' cannot use the restored credential');
    types.delete(type);
  }
  assert.equal(types.size, 0, 'The restore must verify all five source credentials');
  assert.deepEqual((await api(restoredApp, queryPath, { token: recoveredToken, ...query })).rows, sourceRows);
  assert.equal(hash(await download(restoredApp, jobId, recoveredToken)), exportHash);
  const schedules = await api(restoredApp, `/data-platform/schedules?gameId=${gameId}`, { token: recoveredToken });
  assert.equal(schedules.find((item) => item.id === schedule.id)?.enabled, false);
  const restoredAudit = await api(restoredApp, '/audit-logs', { token: recoveredToken });
  assert.ok(restoredAudit.some((item) => item.id === checkpoint.id && item.action === checkpoint.action));
  const waiting = await api(restoredApp, '/workflows/outbox', { token: recoveredToken });
  assert.equal(waiting.find((item) => item.idempotencyKey === waitingKey)?.status, 'PENDING');
  const report = {
    run,
    sourceSchema: source.schema,
    restoredSchema: target.schema,
    recoveryPoint: new Date(recoveryPoint).toISOString(),
    observedRpoMs: recoveryPoint - lastConfirmedWrite,
    observedRtoMs: Date.now() - restoreStarted,
    archivedArtifacts: Object.keys(backup.manifest.artifacts).length,
    verifiedSourceCount: 5,
    queryRows: sourceRows.length,
    authorizedExportSha256: exportHash,
    restoredAuditId: checkpoint.id,
    queuedWork: 'PENDING',
    scheduleEnabled: false,
  };
  await writeFile(join(root, 'report.json'), JSON.stringify(report, null, 2), { flag: 'wx' });
  console.log(JSON.stringify(report));
} finally {
  await stop(sourceApp);
  if (restoredApp) await stop(restoredApp);
}
