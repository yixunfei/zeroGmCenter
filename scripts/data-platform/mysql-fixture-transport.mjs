// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — MySQL 传输（真实通道：docker exec + mysql CLI）。
// query：mysql --batch --raw，解析表头 + 制表符分隔行；NULL 字面量 → null。
// execute：mysql --verbose 逐语句批处理，解析 "Query OK, N rows affected"；遇错即停。
// 凭据只在容器内经 MYSQL_PWD 注入，不进入命令行/日志。有限超时。

import { spawnSync } from 'node:child_process';

import { validateSchemaName } from './mysql-fixture-policy.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';
export { validateSchemaName } from './mysql-fixture-policy.mjs';

const QUERY_TIMEOUT_MS = 60_000;
const EXECUTE_TIMEOUT_MS = 120_000;
const MAX_BUFFER = 16 * 1024 * 1024;

const defaultRun = (command, args, input, { timeout }) => {
  const result = spawnSync(command, args, {
    encoding: 'utf8',
    input,
    maxBuffer: MAX_BUFFER,
    windowsHide: true,
    timeout,
  });
  return {
    status: result.status,
    stdout: result.stdout ?? '',
    stderr: result.stderr ?? '',
    timedOut: result.signal === 'SIGTERM' || result.error?.code === 'ETIMEDOUT',
  };
};

const parseBatchRows = (stdout, label) => {
  const lines = stdout.split('\n').filter((line) => line.length > 0);
  // mysql --batch 对零行结果输出为空（无表头）；退出码已在上层校验，空输出即零行。
  if (lines.length === 0) return [];
  // MySQL 8.4 对 information_schema 的列标签返回大写（COLUMN_NAME），统一小写化。
  const header = lines[0]
    .replace(/\r$/, '')
    .split('\t')
    .map((name) => name.toLowerCase());
  return lines.slice(1).map((line) => {
    const fields = line.replace(/\r$/, '').split('\t');
    if (fields.length !== header.length)
      throw new Error(`${label}: row has ${fields.length} fields, expected ${header.length}`);
    const row = {};
    header.forEach((name, index) => {
      row[name] = fields[index] === 'NULL' ? null : fields[index];
    });
    return row;
  });
};

const parseRowCountSum = (stdout, expected, label) => {
  const lines = stdout.split('\n').filter((line) => line.length > 0);
  const values = [];
  for (const line of lines) {
    const value = line.replace(/\r$/, '');
    if (value.toLowerCase() === 'affected') continue; // 每个结果集的表头
    if (!/^-?\d+$/.test(value)) throw new Error(`${label}: unparsable ROW_COUNT output ${JSON.stringify(line)}`);
    values.push(BigInt(value));
  }
  if (values.length !== expected)
    throw new Error(`${label}: expected ${expected} ROW_COUNT results, got ${values.length}`);
  // ROW_COUNT() 对非 DML 返回 -1；统一按 0 计入观察值。
  return Number(values.reduce((sum, v) => (v > 0n ? sum + v : sum), 0n));
};

export function createMysqlTransport({ container, schema, run = defaultRun, observer, budget = createDeadline() }) {
  validateSchemaName(schema);
  if (typeof container !== 'string' || container.length === 0) throw new Error('container must be a non-empty string');

  const invoke = (mysqlArgs, script, label, useSchema = true) => {
    const timeout = budget.timeout(label === 'execute' ? EXECUTE_TIMEOUT_MS : QUERY_TIMEOUT_MS, label);
    const database = useSchema ? ` ${schema}` : '';
    const shell = [
      'export MYSQL_PWD="$(cat /run/secrets/mysql_admin)"',
      `mysql --batch --raw -u root ${mysqlArgs.join(' ')}${database} <<'GMFIX'`,
      script,
      'GMFIX',
    ].join('\n');
    if (observer) observer({ kind: 'invoke', label, schema });
    const result = run('docker', ['exec', '-i', container, 'sh'], shell, { timeout });
    if (result.timedOut) throw new Error(`${label}: timed out after ${timeout}ms`);
    if (result.status !== 0) {
      throw new Error(`${label}: mysql exit ${result.status}; database output suppressed`);
    }
    budget.check(label);
    return result;
  };

  return {
    budget,
    // 只读查询：返回 [{列名: 字符串|null}]。--batch 输出表头 + 制表符分隔行。
    query(sql) {
      const result = invoke([], sql, 'query');
      if (observer) observer({ kind: 'query', label: 'query' });
      return parseBatchRows(result.stdout, 'query');
    },
    // 写入：同一会话内逐语句取 ROW_COUNT()；批处理遇错即停；返回受影响行数之和。
    execute(sqls) {
      const script = sqls.map((sql) => `${sql}\nSELECT ROW_COUNT() AS affected;`).join('\n');
      const result = invoke([], script, 'execute');
      const affected = parseRowCountSum(result.stdout, sqls.length, 'execute');
      if (observer) observer({ kind: 'execute', label: 'execute', affected });
      return affected;
    },
    // 环境前置检查：库是否存在（不创建，不选库）。
    schemaExists() {
      const sql = `SELECT COUNT(*) AS n FROM information_schema.schemata WHERE schema_name = '${schema}';`;
      const result = invoke([], sql, 'schema-exists', false);
      const rows = parseBatchRows(result.stdout, 'schema-exists');
      if (rows.length !== 1 || !['0', '1'].includes(rows[0].n)) throw new Error('schema-exists: invalid result');
      return rows[0].n === '1';
    },
  };
}
