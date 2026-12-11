import { createHash } from 'node:crypto';

export const images = {
  mysql: 'mysql:8.4',
  mongo: 'mongo:8.0',
  clickhouse: 'clickhouse/clickhouse-server:24.8.14.39',
  elasticsearch: 'docker.elastic.co/elasticsearch/elasticsearch:8.17.0',
  timescale: 'timescale/timescaledb:2.17.2-pg16',
};

const secret = (name) => ({ source: name, target: name });
const port = (target) => ({ target, host_ip: '127.0.0.1', protocol: 'tcp' });
const check = (test) => ({ test, interval: '5s', timeout: '5s', retries: 36, start_period: '20s' });

export function composeConfig(root, pinnedImages) {
  const mount = (file, target) => ({ type: 'bind', source: `${root}/${file}`, target, read_only: true });
  const base = (key, target, dataPath) => ({
    image: pinnedImages[key],
    restart: 'no',
    ports: [port(target)],
    volumes: [{ type: 'volume', source: `${key}_data`, target: dataPath }],
    mem_limit: key === 'elasticsearch' || key === 'clickhouse' ? '2g' : '1g',
    cpus: 2,
    logging: { driver: 'json-file', options: { 'max-size': '10m', 'max-file': '2' } },
  });
  const services = {
    mysql: {
      ...base('mysql', 3306, '/var/lib/mysql'),
      environment: { MYSQL_DATABASE: 'game', MYSQL_ROOT_PASSWORD_FILE: '/run/secrets/mysql_admin' },
      secrets: [secret('mysql_admin'), secret('mysql_reader')],
      healthcheck: check(['CMD', 'mysqladmin', 'ping', '-h', 'localhost', '--silent']),
    },
    mongo: {
      ...base('mongo', 27017, '/data/db'),
      environment: {
        MONGO_INITDB_ROOT_USERNAME: 'gm_admin',
        MONGO_INITDB_ROOT_PASSWORD_FILE: '/run/secrets/mongo_admin',
      },
      secrets: [secret('mongo_admin'), secret('mongo_reader')],
      healthcheck: check(['CMD', 'mongosh', '--quiet', '--eval', 'db.runCommand({ping:1}).ok']),
    },
    timescale: {
      ...base('timescale', 5432, '/var/lib/postgresql/data'),
      environment: {
        POSTGRES_USER: 'gm_admin',
        POSTGRES_DB: 'game',
        POSTGRES_PASSWORD_FILE: '/run/secrets/timescale_admin',
      },
      secrets: [secret('timescale_admin'), secret('timescale_reader')],
      healthcheck: check(['CMD', 'pg_isready', '-U', 'gm_admin', '-d', 'game']),
    },
    clickhouse: {
      ...base('clickhouse', 8123, '/var/lib/clickhouse'),
      secrets: [secret('clickhouse_reader')],
      healthcheck: check(['CMD', 'wget', '-q', '-O', '-', 'http://localhost:8123/ping']),
      ulimits: { nofile: { soft: 262144, hard: 262144 } },
    },
    elasticsearch: {
      ...base('elasticsearch', 9200, '/usr/share/elasticsearch/data'),
      entrypoint: [
        '/bin/bash',
        '-c',
        'cp /run/secrets/elasticsearch_admin /tmp/gm-password; chmod 600 /tmp/gm-password; export ELASTIC_PASSWORD_FILE=/tmp/gm-password; exec /bin/tini -- /usr/local/bin/docker-entrypoint.sh eswrapper',
      ],
      environment: {
        'discovery.type': 'single-node',
        'xpack.security.enabled': 'true',
        'xpack.security.http.ssl.enabled': 'false',
        'xpack.security.transport.ssl.enabled': 'false',
        ES_JAVA_OPTS: '-Xms512m -Xmx512m',
        ELASTIC_PASSWORD_FILE: '/run/secrets/elasticsearch_admin',
      },
      secrets: [secret('elasticsearch_admin')],
      healthcheck: check(['CMD-SHELL', 'curl -s -o /dev/null http://localhost:9200/']),
    },
  };
  services.mongo.volumes.push({ type: 'volume', source: 'mongo_config', target: '/data/configdb' });
  services.clickhouse.volumes.push(mount('secrets/clickhouse-users.xml', '/etc/clickhouse-server/users.d/gmweb.xml'));
  services.clickhouse.volumes.push(mount('secrets/clickhouse-client.xml', '/run/secrets/clickhouse-client.xml'));
  services.clickhouse.volumes.push({ type: 'volume', source: 'clickhouse_logs', target: '/var/log/clickhouse-server' });
  const names = Object.keys(images).flatMap((key) => [`${key}_admin`, `${key}_reader`]);
  return {
    services,
    secrets: Object.fromEntries(names.map((name) => [name, { file: `${root}/secrets/${name}` }])),
    volumes: Object.fromEntries(
      [...Object.keys(images).map((key) => `${key}_data`), 'mongo_config', 'clickhouse_logs'].map((name) => [name, {}]),
    ),
  };
}

export function clickhouseUsers(admin, reader) {
  const hash = (value) => createHash('sha256').update(value).digest('hex');
  return `<clickhouse><profiles><gm_readonly><readonly>1</readonly><max_execution_time>15</max_execution_time><max_result_rows>10001</max_result_rows><max_memory_usage>268435456</max_memory_usage></gm_readonly></profiles><users><default remove="remove"/><gm_admin><password_sha256_hex>${hash(admin)}</password_sha256_hex><networks><ip>::/0</ip></networks><profile>default</profile><quota>default</quota><access_management>1</access_management></gm_admin><gm_reader><password_sha256_hex>${hash(reader)}</password_sha256_hex><networks><ip>::/0</ip></networks><profile>gm_readonly</profile><quota>default</quota><allow_databases><database>game</database></allow_databases></gm_reader></users></clickhouse>`;
}
