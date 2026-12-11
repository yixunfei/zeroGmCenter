import fs from 'node:fs';
import { spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { images, composeConfig, clickhouseUsers } from './environment-config.mjs';
import { mongoFixture, timescaleFixture, clickhouseFixture, seedElasticsearch } from './fixtures.mjs';
import { mysqlEnvPrepSql, adminSql } from './mysql-fixture-env.mjs';
import { createMysqlTransport } from './mysql-fixture-transport.mjs';
import { runMysqlFixture } from './mysql-fixture-run.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { writeEnvironmentReport } from './environment-report.mjs';

const workspace = process.cwd();
const project = `gmweb-data-${createHash('sha256').update(workspace.toLowerCase()).digest('hex').slice(0, 8)}`;
const storage = process.env.GM_DOCKER_ROOT;
if (!storage) throw new Error('Set GM_DOCKER_ROOT to your dedicated Docker storage directory');
const root = `${storage}/containers/${project}`;
const mode = process.argv[2] || 'status';
const composeArgs = ['compose', '-p', project, '-f', `${root}/compose.json`];

function run(command, args, input, budget) {
  const timeout = budget?.timeout(120000, 'mysql-container-lookup');
  const result = spawnSync(command, args, {
    encoding: 'utf8',
    input,
    maxBuffer: 8 * 1024 * 1024,
    windowsHide: true,
    timeout,
  });
  if (result.status !== 0)
    throw new Error(
      `${command} ${args.slice(0, 3).join(' ')} failed (exit ${result.status}); inspect local Docker logs`,
    );
  budget?.check('mysql-container-lookup');
  return result.stdout.trim();
}

function write(name, value) {
  fs.writeFileSync(`${root}/${name}`, typeof value === 'string' ? value : JSON.stringify(value, null, 2));
}

const readSecret = (name) => fs.readFileSync(`${root}/secrets/${name}`, 'utf8').trim();

function prepare() {
  if (process.platform !== 'win32' || !fs.existsSync(storage))
    throw new Error('Requires the configured Windows Docker storage directory');
  if (
    !run('docker', ['context', 'inspect', '--format', '{{json .Endpoints.docker.Host}}']).includes(
      'dockerDesktopLinuxEngine',
    )
  )
    throw new Error('Expected local Docker Desktop Linux engine');
  for (const dir of ['secrets', 'logs', 'init']) fs.mkdirSync(`${root}/${dir}`, { recursive: true });
  const principal = run('whoami', []);
  run('icacls', [`${root}/secrets`, '/inheritance:r', '/grant:r', `${principal}:(OI)(CI)F`, 'SYSTEM:(OI)(CI)F']);
  for (const key of Object.keys(images))
    for (const role of ['admin', 'reader']) {
      const name = `${key}_${role}`;
      if (!fs.existsSync(`${root}/secrets/${name}`)) write(`secrets/${name}`, randomBytes(32).toString('hex'));
    }
  const pinned = {};
  const manifest = {};
  for (const [key, tag] of Object.entries(images)) {
    const info = JSON.parse(run('docker', ['image', 'inspect', tag]))[0];
    pinned[key] = info.RepoDigests[0];
    manifest[key] = { tag, digest: pinned[key], id: info.Id, platform: `${info.Os}/${info.Architecture}` };
  }
  write('images.json', manifest);
  write(
    'secrets/clickhouse-users.xml',
    clickhouseUsers(readSecret('clickhouse_admin'), readSecret('clickhouse_reader')),
  );
  write(
    'secrets/clickhouse-client.xml',
    `<config><user>gm_admin</user><password>${readSecret('clickhouse_admin')}</password></config>`,
  );
  write('compose.json', composeConfig(root, pinned));
  write(
    'ENVIRONMENT.md',
    `# GM Web local data environment\n\nStatus: prepared; integration verification pending.\nWorkspace: ${workspace}\nProject: ${project}\nCompose: ${root}/compose.json\nCredentials: ${root}/secrets (restricted ACL).\nImages: ${root}/images.json\nNamed volumes reside in the verified Docker Desktop VHDX for this Docker engine.\nStop: docker compose -p ${project} -f ${root}/compose.json stop\nNo existing project data is modified.\n`,
  );
  run('docker', [...composeArgs, 'config', '--quiet']);
  console.log(`Prepared ${root}`);
}

function ports() {
  const internal = { mysql: 3306, mongo: 27017, clickhouse: 8123, elasticsearch: 9200, timescale: 5432 };
  return Object.fromEntries(
    Object.entries(internal).map(([key, value]) => [
      key,
      Number(
        run('docker', [...composeArgs, 'port', key, String(value)])
          .split(':')
          .at(-1),
      ),
    ]),
  );
}

function container(key, budget) {
  return run('docker', [...composeArgs, 'ps', '-q', key], undefined, budget);
}

// MySQL：环境准备（库/账号/授权）与两表夹具执行分开；夹具走安全执行器。
async function seedMysqlFixture() {
  const budget = createDeadline();
  const mysqlContainer = container('mysql', budget);
  adminSql(mysqlContainer, mysqlEnvPrepSql(), 'mysql-env-prep', { budget });
  const mysqlTransport = createMysqlTransport({ container: mysqlContainer, schema: 'game', budget });
  const fixture = await runMysqlFixture(mysqlTransport.query, mysqlTransport.execute, 'game', { budget });
  if (!fixture.ok) throw new Error(`mysql fixture rejected: ${fixture.reason}`);
  console.log(`mysql fixture ok; write stages=${fixture.writes.stages.length}, affected=${fixture.writes.count}`);
  return fixture;
}

async function seed() {
  const exposed = ports();
  await seedMysqlFixture();
  run('docker', ['exec', '-i', container('mongo'), 'mongosh', '--quiet'], mongoFixture);
  run('docker', ['exec', '-i', container('timescale'), 'sh'], timescaleFixture);
  run(
    'docker',
    [
      'exec',
      '-i',
      container('clickhouse'),
      'clickhouse-client',
      '--config-file',
      '/run/secrets/clickhouse-client.xml',
      '--multiquery',
    ],
    clickhouseFixture,
  );
  await seedElasticsearch(
    `http://127.0.0.1:${exposed.elasticsearch}`,
    readSecret('elasticsearch_admin'),
    readSecret('elasticsearch_reader'),
  );
  const types = {
    mysql: 'MYSQL',
    mongo: 'MONGODB',
    clickhouse: 'CLICKHOUSE',
    elasticsearch: 'ELASTICSEARCH',
    timescale: 'TIMESCALEDB',
  };
  write(
    'connections.json',
    Object.entries(exposed).map(([key, value]) => ({
      name: `local-${key}`,
      databaseType: types[key],
      host: '127.0.0.1',
      port: value,
      databaseName: key === 'elasticsearch' ? 'players' : 'game',
      username: 'gm_reader',
      passwordFile: `${root}/secrets/${key}_reader`,
      authDatabase: key === 'mongo' ? 'game' : '',
      tls: false,
      allowPublicKeyRetrieval: key === 'mysql',
    })),
  );
  const platformDescriptor = `${root}/platform-connection.json`;
  if (fs.existsSync(platformDescriptor)) {
    const descriptor = JSON.parse(fs.readFileSync(platformDescriptor, 'utf8'));
    descriptor.url = descriptor.url.replace(
      /jdbc:mysql:\/\/127\.0\.0\.1:\d+\//,
      `jdbc:mysql://127.0.0.1:${exposed.mysql}/`,
    );
    write('platform-connection.json', descriptor);
  }
  console.log(`Seeded five databases; read-only connection descriptors: ${root}/connections.json`);
}

function archive() {
  const manifest = JSON.parse(fs.readFileSync(`${root}/images.json`, 'utf8'));
  for (const [key, image] of Object.entries(manifest)) {
    const directory = `${storage}/images/${key}/${image.digest.split(':').at(-1).slice(0, 16)}`;
    fs.mkdirSync(directory, { recursive: true });
    if (!fs.existsSync(`${directory}/image.tar`))
      run('docker', ['image', 'save', '--output', `${directory}/image.tar`, image.tag]);
    fs.writeFileSync(`${directory}/source.json`, JSON.stringify(image, null, 2));
    console.log(`Archived ${key}: ${directory}`);
  }
}

try {
  if (mode === 'prepare') prepare();
  else if (mode === 'start') {
    run('docker', [...composeArgs, 'up', '-d', '--wait', '--wait-timeout', '180']);
    console.log('Five database containers started');
  } else if (mode === 'seed') await seed();
  else if (mode === 'mysql-fixture') {
    const budget = createDeadline();
    const mysqlTransport = createMysqlTransport({ container: container('mysql', budget), schema: 'game', budget });
    if (!mysqlTransport.schemaExists()) throw new Error('mysql fixture: schema game missing; run prepare/start first');
    const fixture = await runMysqlFixture(mysqlTransport.query, mysqlTransport.execute, 'game', { budget });
    console.log(JSON.stringify(fixture));
    if (!fixture.ok) process.exitCode = 1;
  } else if (mode === 'archive') archive();
  else if (mode === 'report') writeEnvironmentReport(root, project, workspace, run);
  else if (mode === 'stop') {
    run('docker', [...composeArgs, 'stop']);
    console.log('Stopped; data retained');
  } else if (mode === 'status') console.log(run('docker', [...composeArgs, 'ps']));
  else throw new Error('Mode must be prepare/start/seed/mysql-fixture/archive/status/stop');
} catch (error) {
  if (fs.existsSync(root)) fs.appendFileSync(`${root}/ENVIRONMENT.md`, `\nStep ${mode} failed: ${error.message}\n`);
  console.error(error.message);
  process.exitCode = 1;
}
