// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — 夹具常量（唯一来源）。

export const BASE_COLUMNS = ['id', 'game_key', 'server_id', 'region', 'channel', 'name', 'balance', 'created_at'];

export const NEW_COLUMNS = ['amount_dec', 'uint_big', 'big_signed'];

// 规范快照域固定十一列（D05 §2.1 顺序）。
export const SNAPSHOT_COLUMNS = [...BASE_COLUMNS, ...NEW_COLUMNS];

// 基础列按 D04 §2.2 的 data_type 白名单；新增三列按精确 column_type。
export const BASE_TYPES = {
  id: 'bigint',
  game_key: 'varchar',
  server_id: 'varchar',
  region: 'varchar',
  channel: 'varchar',
  name: 'varchar',
  balance: 'decimal',
  created_at: 'timestamp',
};

export const NEW_TYPES = {
  amount_dec: 'decimal(38,6)',
  uint_big: 'bigint unsigned',
  big_signed: 'bigint',
};

export const TABLES = ['players', 'players_s1'];

// 完整夹具身份（D05 §2.5）。NULL 身份按非夹具处理。
export const PLAYERS_FIXTURE_IDENTITIES = [
  { id: 1, gameKey: 'alpha', serverId: 's1' },
  { id: 2, gameKey: 'alpha', serverId: 's2' },
  { id: 3, gameKey: 'beta', serverId: 's1' },
];

export const P2_FIRST_ID = 1001;
export const P2_LAST_ID = 1425;

export const S1_FIXTURE_IDENTITIES = [{ id: 1, gameKey: 'alpha', serverId: 's1' }];

// 三数值（D05 §2.6）。SQL 中一律使用十进制/整数字面量。
export const UINT_BIG_VALUE = '18446744073709551615';
export const BIG_SIGNED_VALUE = '9007199254740993';

export const BASE_ROWS = [
  {
    id: 1,
    gameKey: 'alpha',
    serverId: 's1',
    region: 'asia',
    channel: 'direct',
    name: 'Ada',
    balance: '125.50',
    createdAt: '2026-01-01 12:00:00',
    amountDec: '0.100000',
  },
  {
    id: 2,
    gameKey: 'alpha',
    serverId: 's2',
    region: 'eu',
    channel: 'steam',
    name: 'Lin',
    balance: '50.25',
    createdAt: '2026-01-02 12:00:00',
    amountDec: '0.200000',
  },
  {
    id: 3,
    gameKey: 'beta',
    serverId: 's1',
    region: 'asia',
    channel: 'direct',
    name: 'Bo',
    balance: '0.00',
    createdAt: '2026-01-03 12:00:00',
    amountDec: '-0.300000',
  },
];

// 固定聚合预期（D05 §2.7，字符串比较避免浮点）。键与 fixtureAggregateSql 输出列一致。
export const EXPECTED_AGGREGATES = {
  alpha_sum: '0.300000',
  beta_sum: '-0.300000',
  p2_sum: '42.500000',
};

// 快照 digest 的空占位：表不存在时的规范值。
export const EMPTY_SNAPSHOT = { n: 0n, digest: 'EMPTY', absent: true };
