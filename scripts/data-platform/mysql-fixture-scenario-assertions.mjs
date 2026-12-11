const queryOne = async (transport, sql) => {
  const rows = await transport.query(sql);
  if (rows.length !== 1) throw new Error(`expected one row, got ${rows.length}`);
  return rows[0];
};

export function captureTables(transport) {
  return Object.fromEntries(
    ['players', 'players_s1'].map((table) => {
      const layout = transport.query(`SELECT column_name, column_type FROM information_schema.columns
      WHERE table_schema=DATABASE() AND table_name='${table}' ORDER BY ordinal_position;`);
      const rows = layout.length
        ? transport.query(`SELECT ${layout.map((c) => c.column_name).join(',')} FROM ${table} ORDER BY id;`)
        : [];
      return [table, { layout, rows }];
    }),
  );
}

const EXPECTED_11 = [
  'amount_dec',
  'balance',
  'big_signed',
  'channel',
  'created_at',
  'game_key',
  'id',
  'name',
  'region',
  'server_id',
  'uint_big',
];

const columnList = (transport, table) =>
  transport
    .query(
      `SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = '${table}';`,
    )
    .map((r) => r.column_name)
    .sort()
    .join(',');

export const assertLayout = async (transport) => {
  for (const table of ['players', 'players_s1']) {
    const actual = await columnList(transport, table);
    if (actual !== EXPECTED_11.join(',')) throw new Error(`${table} layout ${actual}`);
  }
};

export const assertAnchors = async (transport) => {
  // 夹具域计数（基础三身份 + 425 行 p2）；保护行不进入计数。
  const counts = await queryOne(
    transport,
    `SELECT (SELECT COUNT(*) FROM players
       WHERE (id=1 AND game_key='alpha' AND server_id='s1') OR (id=2 AND game_key='alpha' AND server_id='s2')
          OR (id=3 AND game_key='beta' AND server_id='s1') OR (id BETWEEN 1001 AND 1425 AND game_key='p2' AND server_id='p2')) AS p,
      (SELECT COUNT(*) FROM players_s1 WHERE id=1 AND game_key='alpha' AND server_id='s1') AS s;`,
  );
  if (counts.p !== '428' || counts.s !== '1')
    throw new Error(`fixture-domain counts players=${counts.p} s1=${counts.s}, expected 428/1`);
  const sums = await queryOne(
    transport,
    `SELECT SUM(CASE WHEN id IN (1,2,3) THEN amount_dec END) AS base_sum,
       SUM(CASE WHEN id BETWEEN 1001 AND 1425 THEN amount_dec END) AS p2_sum FROM players;`,
  );
  if (sums.base_sum !== '0.000000' || sums.p2_sum !== '42.500000')
    throw new Error(`sums base=${sums.base_sum} p2=${sums.p2_sum}`);
  const sample = await queryOne(transport, `SELECT amount_dec, uint_big, big_signed FROM players WHERE id = 1;`);
  if (
    sample.amount_dec !== '0.100000' ||
    sample.uint_big !== '18446744073709551615' ||
    sample.big_signed !== '9007199254740993'
  )
    throw new Error(`id=1 values wrong: ${JSON.stringify(sample)}`);
};

export async function assertScenarioSamples(scenario, transport, record) {
  if (scenario.checks?.includes('both-null-samples')) {
    for (const table of ['players', 'players_s1']) {
      const row = await queryOne(transport, `SELECT name,amount_dec,uint_big,big_signed FROM ${table} WHERE id=7;`);
      if (row.name !== 'protected' || row.amount_dec !== null || row.uint_big !== null || row.big_signed !== null)
        throw new Error('upgraded non-fixture sample changed');
    }
    record.checks.push('both-null-samples-preserved');
  }
  if (scenario.checks?.includes('no-id7-in-s1')) {
    const rows = await transport.query(`SELECT COUNT(*) AS n FROM players_s1 WHERE id = 7;`);
    if (rows[0].n !== '0') throw new Error('players-own id=7 was copied into empty s1');
    record.checks.push('id7-not-copied');
  }
  if (scenario.checks?.includes('protected-rows')) {
    const preserved = await queryOne(
      transport,
      `SELECT (SELECT COUNT(*) FROM players WHERE id IN (7,500,2000)) AS kept,
           (SELECT COUNT(*) FROM players_s1 WHERE id IN (7,500,2000)) AS kept_s1;`,
    );
    if (preserved.kept !== '3' || preserved.kept_s1 !== '0')
      throw new Error(`protected rows kept=${preserved.kept} s1=${preserved.kept_s1}`);
    const id7 = await queryOne(transport, `SELECT amount_dec, uint_big FROM players WHERE id = 7;`);
    if (id7.amount_dec !== null || id7.uint_big !== null)
      throw new Error('id=7 non-fixture row was backfilled (must stay outside fixture domain)');
    const p2extra = await queryOne(transport, `SELECT amount_dec FROM players WHERE id = 2000;`);
    if (p2extra.amount_dec !== '5.000000') throw new Error('extra p2 row outside 1001..1425 was overwritten');
    const nullIdentity = await queryOne(transport, `SELECT amount_dec FROM players WHERE id = 500;`);
    if (nullIdentity.amount_dec !== null) throw new Error('non-retained NULL-identity row was backfilled');
    record.checks.push('protected-rows-preserved');
  }
  if (scenario.checks?.includes('bad-values-preserved')) {
    const bad = await queryOne(transport, `SELECT amount_dec, big_signed, uint_big FROM players WHERE id = 1;`);
    if (bad.amount_dec !== '9.900000' || bad.big_signed !== '42')
      throw new Error(`original bad values overwritten: ${JSON.stringify(bad)}`);
    if (bad.uint_big !== '18446744073709551615') throw new Error('NULL backfill did not run for id=1 uint_big');
    record.checks.push('bad-values-preserved-null-filled');
  }
}
