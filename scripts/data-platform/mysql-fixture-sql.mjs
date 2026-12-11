// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — SQL 生成（投影/身份/DDL/DML/锚点）。
// 全部语句生成纯函数；引用列仅限常量名，不拼接用户输入。
// 规范：D05 §2.2/§2.6/§2.7。

import {
  BASE_ROWS,
  BASE_TYPES,
  BIG_SIGNED_VALUE,
  NEW_TYPES,
  P2_FIRST_ID,
  P2_LAST_ID,
  PLAYERS_FIXTURE_IDENTITIES,
  SNAPSHOT_COLUMNS,
  S1_FIXTURE_IDENTITIES,
  UINT_BIG_VALUE,
} from './mysql-fixture-constants.mjs';

const p2Range = `(id BETWEEN ${P2_FIRST_ID} AND ${P2_LAST_ID} AND game_key <=> 'p2' AND server_id <=> 'p2')`;

const identityPredicate = (row) =>
  `(id = ${row.id} AND game_key <=> '${row.gameKey}' AND server_id <=> '${row.serverId}')`;

const playersFixturePredicate = () => PLAYERS_FIXTURE_IDENTITIES.map(identityPredicate).concat([p2Range]).join(' OR ');

const s1FixturePredicate = () => S1_FIXTURE_IDENTITIES.map(identityPredicate).join(' OR ');

// D05 §2.2 唯一投影生成式：存在列 "<列> AS <列>"，缺失列 "NULL AS <列>"。
// 缺失只允许 SQL 常量 NULL；禁止 CASE/COALESCE 碰缺列。
export function projectionFor(table, existingColumns) {
  const present = new Set(existingColumns);
  return SNAPSHOT_COLUMNS.map((column) => (present.has(column) ? `${column} AS ${column}` : `NULL AS ${column}`)).join(
    ', ',
  );
}

// 摘要外壳：内层投影固定十一列；外层 COALESCE/CAST 规范域，缺列用 '~N~' 占位。
export function snapshotSql(table, existingColumns) {
  const present = new Set(existingColumns);
  const digestParts = SNAPSHOT_COLUMNS.map((column) =>
    present.has(column) ? `COALESCE(CAST(${column} AS CHAR),'~N~')` : `'~N~'`,
  );
  const fixturePredicate = table === 'players' ? playersFixturePredicate() : s1FixturePredicate();
  return `SELECT COUNT(*) AS n,
       COALESCE(SUM(CRC32(CONCAT_WS('#',
         ${digestParts.join(', ')}))), 0) AS digest
FROM (
  SELECT ${projectionFor(table, existingColumns)}
  FROM ${table}
  WHERE NOT (${fixturePredicate})
) AS canon;`;
}

// 只读预检 SQL（G0/G0'/LAYOUT/类型/身份）。
export function tableExistsSql(schema, table) {
  return `SELECT COUNT(*) AS n FROM information_schema.tables
WHERE table_schema = '${schema}' AND table_name = '${table}';`;
}

export function tableLayoutSql(schema, table) {
  return `SELECT column_name, data_type, column_type FROM information_schema.columns
WHERE table_schema = '${schema}' AND table_name = '${table}';`;
}

export function typeMismatchSql(schema, table) {
  const checks = [];
  for (const [name, dataType] of Object.entries(BASE_TYPES))
    checks.push(`(column_name = '${name}' AND data_type <> '${dataType}')`);
  for (const [name, columnType] of Object.entries(NEW_TYPES))
    checks.push(`(column_name = '${name}' AND column_type <> '${columnType}')`);
  return `SELECT column_name, data_type, column_type FROM information_schema.columns
WHERE table_schema = '${schema}' AND table_name = '${table}'
  AND (${checks.join(' OR ')});`;
}

export function retainedIdentitySql(schema, table) {
  // 保留 id 范围：players 1/2/3 与 1001..1425；s1 仅 1。
  // 返回行由执行器逐行比对完整身份；NULL 身份不匹配即冲突。
  const scope = table === 'players' ? 'id BETWEEN 1 AND 3 OR id BETWEEN 1001 AND 1425' : 'id = 1';
  return `SELECT id, game_key, server_id FROM ${schema}.${table}
WHERE ${scope};`;
}

// 写入计划 SQL（D05 §2.6；仅在预检全过后发送）。

export function createPlayersSql() {
  return `CREATE TABLE players (
  id BIGINT PRIMARY KEY,
  game_key VARCHAR(40), server_id VARCHAR(40), region VARCHAR(40), channel VARCHAR(40),
  name VARCHAR(80), balance DECIMAL(18,2), created_at TIMESTAMP,
  amount_dec DECIMAL(38,6), uint_big BIGINT UNSIGNED, big_signed BIGINT
);`;
}

export function createS1LikeSql() {
  return `CREATE TABLE players_s1 LIKE players;`;
}

export function addColumnSql(table, column) {
  const columnType = {
    amount_dec: 'DECIMAL(38,6) NULL',
    uint_big: 'BIGINT UNSIGNED NULL',
    big_signed: 'BIGINT NULL',
  }[column];
  return `ALTER TABLE ${table} ADD COLUMN ${column} ${columnType};`;
}

export function insertBaseRowsSql() {
  const columnList = SNAPSHOT_COLUMNS.join(', ');
  const values = BASE_ROWS.map(
    (row) =>
      `  (${row.id},'${row.gameKey}','${row.serverId}','${row.region}','${row.channel}',` +
      `'${row.name}',${row.balance},'${row.createdAt}',${row.amountDec},${UINT_BIG_VALUE},${BIG_SIGNED_VALUE})`,
  ).join(',\n');
  return `INSERT IGNORE INTO players\n  (${columnList})\nVALUES\n${values};`;
}

export function insertP2RowsSql() {
  const columnList = SNAPSHOT_COLUMNS.join(', ');
  // D03 §3 阶段 7 形状：WITH RECURSIVE + 显式列表，SQL 十进制字面量。
  return `INSERT IGNORE INTO players\n  (${columnList})
WITH RECURSIVE n AS (SELECT 1 AS v UNION ALL SELECT v+1 FROM n WHERE v < ${P2_LAST_ID - P2_FIRST_ID + 1})
SELECT 1000+v, 'p2', 'p2', 'asia', 'direct', CONCAT('P2-', v), v*0.25, '2026-01-04 12:00:00',
       0.100000, ${UINT_BIG_VALUE}, ${BIG_SIGNED_VALUE}
FROM n;`;
}

export function copyS1Sql() {
  const columnList = SNAPSHOT_COLUMNS.join(', ');
  return `INSERT IGNORE INTO players_s1\n  (${columnList})
SELECT ${SNAPSHOT_COLUMNS.join(', ')}
FROM players
WHERE id = 1 AND game_key = 'alpha' AND server_id = 's1';`;
}

function strictIdentityPredicate(strict) {
  return (row) => `(id = ${row.id} AND game_key ${strict} '${row.gameKey}' AND server_id ${strict} '${row.serverId}')`;
}

export function backfillPlayersSql() {
  const strict = strictIdentityPredicate('=');
  const scope = PLAYERS_FIXTURE_IDENTITIES.map(strict)
    .concat([`(id BETWEEN ${P2_FIRST_ID} AND ${P2_LAST_ID} AND game_key = 'p2' AND server_id = 'p2')`])
    .join(' OR ');
  const cases = PLAYERS_FIXTURE_IDENTITIES.map(
    (row) => `    WHEN ${strict(row)} THEN ${BASE_ROWS.find((b) => b.id === row.id).amountDec}`,
  ).join('\n');
  return [
    `UPDATE players SET amount_dec = CASE\n${cases}\n    ELSE 0.100000 END
WHERE amount_dec IS NULL AND (${scope});`,
    `UPDATE players SET uint_big = ${UINT_BIG_VALUE}
WHERE uint_big IS NULL AND (${scope});`,
    `UPDATE players SET big_signed = ${BIG_SIGNED_VALUE}
WHERE big_signed IS NULL AND (${scope});`,
  ];
}

export function backfillS1Sql() {
  const strict = strictIdentityPredicate('=');
  const scope = S1_FIXTURE_IDENTITIES.map(strict).join(' OR ');
  return [
    `UPDATE players_s1 SET amount_dec = 0.100000
WHERE amount_dec IS NULL AND (${scope});`,
    `UPDATE players_s1 SET uint_big = ${UINT_BIG_VALUE}
WHERE uint_big IS NULL AND (${scope});`,
    `UPDATE players_s1 SET big_signed = ${BIG_SIGNED_VALUE}
WHERE big_signed IS NULL AND (${scope});`,
  ];
}

// 锚点与聚合观察（D05 §2.7）。行级查询返回原值字符串，不经 number。
export function anchorSql() {
  const loose = strictIdentityPredicate('<=>');
  const baseRows = PLAYERS_FIXTURE_IDENTITIES.map(
    (row) =>
      `      WHEN ${loose(row)}
       AND amount_dec <=> ${BASE_ROWS.find((b) => b.id === row.id).amountDec} AND uint_big <=> ${UINT_BIG_VALUE} AND big_signed <=> ${BIG_SIGNED_VALUE} THEN 1`,
  ).join('\n');
  return `SELECT
  (SELECT COUNT(*) <> 3 OR COUNT(*) <> SUM(CASE
${baseRows}
      ELSE 0 END)
   FROM players
   WHERE ${PLAYERS_FIXTURE_IDENTITIES.map(loose).join(' OR ')} ) AS base_bad,
  (SELECT COUNT(*) <> ${P2_LAST_ID - P2_FIRST_ID + 1} FROM players
    WHERE ${p2Range}
      AND amount_dec <=> 0.100000 AND uint_big <=> ${UINT_BIG_VALUE} AND big_signed <=> ${BIG_SIGNED_VALUE}) AS p2_bad,
  (SELECT COUNT(*) <> 1 FROM players_s1
    WHERE ${loose(S1_FIXTURE_IDENTITIES[0])}
      AND amount_dec <=> 0.100000 AND uint_big <=> ${UINT_BIG_VALUE} AND big_signed <=> ${BIG_SIGNED_VALUE}) AS s1_bad;`;
}

export function fixtureAggregateSql() {
  return `SELECT
  SUM(CASE WHEN game_key <=> 'alpha' AND server_id <=> 's1' AND id = 1 THEN amount_dec
           WHEN game_key <=> 'alpha' AND server_id <=> 's2' AND id = 2 THEN amount_dec
           ELSE 0 END) AS alpha_sum,
  SUM(CASE WHEN game_key <=> 'beta' AND server_id <=> 's1' AND id = 3 THEN amount_dec ELSE 0 END) AS beta_sum,
  SUM(CASE WHEN ${p2Range} THEN amount_dec ELSE 0 END) AS p2_sum
FROM players;`;
}

export const writeStageNames = [
  'create-players',
  'add-players-columns',
  'insert-base-rows',
  'create-s1',
  'add-s1-columns',
  'copy-s1',
  'insert-p2-rows',
  'backfill-players',
  'backfill-s1',
];
