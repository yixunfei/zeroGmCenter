// MySQL 夹具已由 H04-MYSQL-FIXTURE-IMPLEMENTATION 的安全执行器取代：
// 预检门禁 + 缺列投影 + 完整身份 + 十一列显式写入（见 mysql-fixture-*.mjs）。
// 旧 mysqlFixture 字符串（旧八列 + SELECT * 拷贝、无预检）已删除，不保留双协议。

export const mongoFixture = `
const fs = require('fs');
const admin = db.getSiblingDB('admin');
admin.auth('gm_admin', fs.readFileSync('/run/secrets/mongo_admin', 'utf8').trim());
const game = db.getSiblingDB('game');
if (!game.getUser('gm_reader')) game.createUser({user:'gm_reader',pwd:fs.readFileSync('/run/secrets/mongo_reader','utf8').trim(),roles:[{role:'read',db:'game'}]});
[{_id:1,game_key:'alpha',server_id:'s1',region:'asia',channel:'direct',name:'Ada',balance:125.5,created_at:new Date('2026-01-01T12:00:00Z')},{_id:2,game_key:'alpha',server_id:'s2',region:'eu',channel:'steam',name:'Lin',balance:50.25,created_at:new Date('2026-01-02T12:00:00Z')}].forEach(row=>game.players.replaceOne({_id:row._id},row,{upsert:true}));
print('MongoDB fixtures ready');
game.players.bulkWrite(Array.from({length:425},(_,i)=>({replaceOne:{filter:{_id:1001+i},replacement:{_id:1001+i,game_key:'p2',server_id:'p2',region:'asia',channel:'direct',name:'P2-'+(i+1),balance:(i+1)*0.25,created_at:new Date('2026-01-04T12:00:00Z')},upsert:true}})));
`;

export const timescaleFixture = String.raw`
export PGPASSWORD="$(cat /run/secrets/timescale_admin)"
reader=$(cat /run/secrets/timescale_reader)
psql -v ON_ERROR_STOP=1 -U gm_admin -d game <<SQL
CREATE EXTENSION IF NOT EXISTS timescaledb;
SELECT 'CREATE ROLE gm_reader LOGIN PASSWORD ''$reader''' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='gm_reader')\gexec
CREATE TABLE IF NOT EXISTS players (id BIGINT, game_key TEXT, server_id TEXT, region TEXT, channel TEXT, name TEXT, balance NUMERIC(18,2), created_at TIMESTAMPTZ NOT NULL, PRIMARY KEY(id,created_at));
SELECT create_hypertable('players','created_at',if_not_exists=>true);
INSERT INTO players VALUES (1,'alpha','s1','asia','direct','Ada',125.50,'2026-01-01T12:00:00Z'),(2,'alpha','s2','eu','steam','Lin',50.25,'2026-01-02T12:00:00Z') ON CONFLICT DO NOTHING;
INSERT INTO players SELECT 1000+n,'p2','p2','asia','direct','P2-'||n,n*0.25,'2026-01-04T12:00:00Z' FROM generate_series(1,425) n ON CONFLICT DO NOTHING;
GRANT CONNECT ON DATABASE game TO gm_reader;
GRANT USAGE ON SCHEMA public TO gm_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO gm_reader;
ALTER ROLE gm_reader SET default_transaction_read_only=on;
SQL
`;

export const clickhouseFixture = `
CREATE DATABASE IF NOT EXISTS game;
CREATE TABLE IF NOT EXISTS game.players (id UInt64, game_key String, server_id String, region String, channel String, name String, balance Decimal(18,2), created_at DateTime64(3,'UTC')) ENGINE=MergeTree ORDER BY (game_key,server_id,id);
INSERT INTO game.players SELECT 1,'alpha','s1','asia','direct','Ada',125.50,toDateTime64('2026-01-01 12:00:00',3,'UTC') WHERE NOT EXISTS (SELECT 1 FROM game.players WHERE id=1);
INSERT INTO game.players SELECT 2,'alpha','s2','eu','steam','Lin',50.25,toDateTime64('2026-01-02 12:00:00',3,'UTC') WHERE NOT EXISTS (SELECT 1 FROM game.players WHERE id=2);
INSERT INTO game.players SELECT 1001+number,'p2','p2','asia','direct',concat('P2-',toString(number+1)),(number+1)*0.25,toDateTime64('2026-01-04 12:00:00',3,'UTC') FROM numbers(425) WHERE 1001+number NOT IN (SELECT id FROM game.players);
`;

export async function seedElasticsearch(address, admin, reader) {
  const call = async (method, route, body) => {
    const response = await fetch(`${address}${route}`, {
      method,
      headers: {
        Authorization: `Basic ${Buffer.from(`elastic:${admin}`).toString('base64')}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(15000),
    });
    if (!response.ok && !(route === '/players' && response.status === 400))
      throw new Error(`Elasticsearch fixture ${route}: HTTP ${response.status}`);
    await response.arrayBuffer();
  };
  await call('PUT', '/_security/role/gm_reader', {
    cluster: [],
    indices: [{ names: ['players'], privileges: ['read', 'view_index_metadata'] }],
  });
  await call('PUT', '/_security/user/gm_reader', { password: reader, roles: ['gm_reader'] });
  await call('PUT', '/players', {
    mappings: {
      properties: {
        id: { type: 'long' },
        game_key: { type: 'keyword' },
        server_id: { type: 'keyword' },
        region: { type: 'keyword' },
        channel: { type: 'keyword' },
        name: { type: 'keyword' },
        balance: { type: 'double' },
        created_at: { type: 'date' },
      },
    },
  });
  await call('PUT', '/players/_doc/1?refresh=true', {
    id: 1,
    game_key: 'alpha',
    server_id: 's1',
    region: 'asia',
    channel: 'direct',
    name: 'Ada',
    balance: 125.5,
    created_at: '2026-01-01T12:00:00Z',
  });
  await call('PUT', '/players/_doc/2?refresh=true', {
    id: 2,
    game_key: 'alpha',
    server_id: 's2',
    region: 'eu',
    channel: 'steam',
    name: 'Lin',
    balance: 50.25,
    created_at: '2026-01-02T12:00:00Z',
  });
  const bulk = Array.from(
    { length: 425 },
    (_, i) =>
      JSON.stringify({ index: { _index: 'players', _id: 1001 + i } }) +
      '\n' +
      JSON.stringify({
        id: 1001 + i,
        game_key: 'p2',
        server_id: 'p2',
        region: 'asia',
        channel: 'direct',
        name: `P2-${i + 1}`,
        balance: (i + 1) * 0.25,
        created_at: '2026-01-04T12:00:00Z',
      }) +
      '\n',
  ).join('');
  const response = await fetch(`${address}/_bulk?refresh=true`, {
    method: 'POST',
    headers: {
      Authorization: `Basic ${Buffer.from(`elastic:${admin}`).toString('base64')}`,
      'Content-Type': 'application/x-ndjson',
    },
    body: bulk,
    signal: AbortSignal.timeout(15000),
  });
  if (!response.ok || (await response.json()).errors) throw new Error('Elasticsearch batch fixtures failed');
}
