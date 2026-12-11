const OLD8_COLUMNS = `id BIGINT PRIMARY KEY, game_key VARCHAR(40), server_id VARCHAR(40), region VARCHAR(40), channel VARCHAR(40), name VARCHAR(80), balance DECIMAL(18,2), created_at TIMESTAMP`;
const FULL11_COLUMNS = `${OLD8_COLUMNS}, amount_dec DECIMAL(38,6), uint_big BIGINT UNSIGNED, big_signed BIGINT`;
const OLD8_PLAYERS_DDL = `CREATE TABLE players (${OLD8_COLUMNS});`;
const OLD8_S1_DDL = `CREATE TABLE players_s1 (${OLD8_COLUMNS});`;
const BASE3_INSERT = `INSERT INTO players (id,game_key,server_id,region,channel,name,balance,created_at) VALUES (1,'alpha','s1','asia','direct','Ada',125.50,'2026-01-01 12:00:00'),(2,'alpha','s2','eu','steam','Lin',50.25,'2026-01-02 12:00:00'),(3,'beta','s1','asia','direct','Bo',0,'2026-01-03 12:00:00');`;
const FULL11_PLAYERS_DDL = `CREATE TABLE players (${FULL11_COLUMNS});`;

export const scenarios = [
  { name: 's01-both-absent', seed: '', expect: 'ok' },
  { name: 's02-players-only-old8', seed: OLD8_PLAYERS_DDL + BASE3_INSERT, expect: 'ok' },
  { name: 's03-s1-only-old8', seed: OLD8_S1_DDL, expect: 'ok' },
  { name: 's04-both-old8', seed: `${OLD8_PLAYERS_DDL} ${BASE3_INSERT} ${OLD8_S1_DDL}`, expect: 'ok' },
  {
    name: 's05-partial-new-column',
    seed: `CREATE TABLE players (${OLD8_COLUMNS}, amount_dec DECIMAL(38,6)); ${BASE3_INSERT} ${OLD8_S1_DDL}`,
    expect: 'ok',
  },
  { name: 's06-complete-repeat-idempotent', seed: '', expect: 'ok', repeat: 2 },
  { name: 's07-empty-old8-table', seed: `${OLD8_PLAYERS_DDL} ${OLD8_S1_DDL}`, expect: 'ok' },
  {
    name: 's08-bad-new-column-type',
    seed: `CREATE TABLE players (${OLD8_COLUMNS}, amount_dec DOUBLE); ${BASE3_INSERT}`,
    expect: 'rejected',
    unchanged: 'players-columns',
  },
  {
    name: 's09-missing-base-column',
    seed: `CREATE TABLE players (id BIGINT PRIMARY KEY, game_key VARCHAR(40), server_id VARCHAR(40), region VARCHAR(40), name VARCHAR(80), balance DECIMAL(18,2), created_at TIMESTAMP);`,
    expect: 'rejected',
    unchanged: 'players-columns',
  },
  {
    name: 's10-retained-id-foreign-identity',
    seed: `${OLD8_PLAYERS_DDL} INSERT INTO players VALUES (2,'other','s2','eu','steam','X',1.00,'2026-01-02 12:00:00');`,
    expect: 'rejected',
    unchanged: 'players-rows',
  },
  {
    name: 's11-retained-id-null-identity',
    seed: `${OLD8_PLAYERS_DDL} INSERT INTO players VALUES (1001,NULL,'p2','asia','direct','X',1.00,'2026-01-01 12:00:00');`,
    expect: 'rejected',
    unchanged: 'players-rows',
  },
  {
    name: 's12-protected-rows-preserved',
    seed: `${FULL11_PLAYERS_DDL} ${OLD8_S1_DDL}
INSERT INTO players VALUES (1,'alpha','s1','asia','direct','Ada',125.50,'2026-01-01 12:00:00',NULL,NULL,NULL),
 (2,'alpha','s2','eu','steam','Lin',50.25,'2026-01-02 12:00:00',0.200000,18446744073709551615,9007199254740993),
 (3,'beta','s1','asia','direct','Bo',0,'2026-01-03 12:00:00',-0.300000,NULL,9007199254740993),
 (7,'alpha','s1','eu','steam','Carol',9.99,'2026-02-01 12:00:00',NULL,NULL,NULL),
 (500,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL),
 (2000,'p2','p2','asia','direct','Extra',1.00,'2026-03-01 12:00:00',5.000000,NULL,NULL);`,
    expect: 'ok',
    checks: ['no-id7-in-s1', 'protected-rows'],
  },
  {
    name: 's13-bad-original-values-fail-anchor',
    seed: `${FULL11_PLAYERS_DDL} ${OLD8_S1_DDL}
INSERT INTO players VALUES (1,'alpha','s1','asia','direct','Ada',125.50,'2026-01-01 12:00:00',9.900000,NULL,42),
 (2,'alpha','s2','eu','steam','Lin',50.25,'2026-01-02 12:00:00',NULL,NULL,NULL),
 (3,'beta','s1','asia','direct','Bo',0,'2026-01-03 12:00:00',NULL,NULL,NULL);`,
    expect: 'anchor-failed',
    checks: ['bad-values-preserved'],
  },
];

export { OLD8_COLUMNS, FULL11_COLUMNS };

// D02 adds actual s1 rejection and both-table upgrade protection cases.
scenarios.push(
  {
    name: 's14-s1-bad-type',
    seed: OLD8_PLAYERS_DDL + BASE3_INSERT + `CREATE TABLE players_s1 (${OLD8_COLUMNS}, amount_dec DOUBLE);`,
    expect: 'rejected',
  },
  {
    name: 's15-s1-foreign-identity',
    seed:
      OLD8_PLAYERS_DDL +
      BASE3_INSERT +
      OLD8_S1_DDL +
      `INSERT INTO players_s1 (id,game_key,server_id) VALUES (1,'external','s1');`,
    expect: 'rejected',
  },
  {
    name: 's16-s1-null-identity',
    seed:
      OLD8_PLAYERS_DDL +
      BASE3_INSERT +
      OLD8_S1_DDL +
      `INSERT INTO players_s1 (id,game_key,server_id) VALUES (1,'alpha',NULL);`,
    expect: 'rejected',
  },
);
const protectedSeed = (columns) =>
  ['players', 'players_s1']
    .map(
      (table) =>
        `CREATE TABLE ${table} (${columns}); INSERT INTO ${table} (id,game_key,server_id,name) VALUES (7,'alpha','s1','protected');`,
    )
    .join('\n');
let next = 17;
for (const [layout, columns, injectColumn] of [
  ['old8', OLD8_COLUMNS, 'amount_dec'],
  ['partial', OLD8_COLUMNS + ', amount_dec DECIMAL(38,6)', 'uint_big'],
  ['full11', FULL11_COLUMNS, 'amount_dec'],
]) {
  scenarios.push({
    name: `s${next++}-${layout}-protected-null`,
    seed: protectedSeed(columns),
    expect: 'ok',
    checks: ['both-null-samples'],
  });
  for (const table of ['players', 'players_s1'])
    scenarios.push({
      name: `s${next++}-${layout}-fault-${table}`,
      seed: protectedSeed(columns),
      expect: 'snapshot-failed',
      inject: table,
      injectColumn,
    });
}
