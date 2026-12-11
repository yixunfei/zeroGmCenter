// H04-MYSQL-FIXTURE-IMPLEMENTATION / R1 — 仅 MySQL 夹具执行入口（正式 CLI）。
// 用法：node scripts/data-platform/mysql-fixture-cli.mjs --container <mysql容器> --schema <库名>
// 前置：容器运行中、凭据文件就位、目标库已存在（环境准备另行完成）。
// 输出脱敏 JSON 报告；成功退出 0，夹具失败/预检拒绝退出 1，前置缺失退出 2。

import { createMysqlTransport, validateSchemaName } from './mysql-fixture-transport.mjs';
import { runMysqlFixture } from './mysql-fixture-run.mjs';
import { createDeadline } from './mysql-fixture-budget.mjs';

const args = process.argv.slice(2);
const option = (name) => {
  const index = args.indexOf(`--${name}`);
  if (index === -1 || index + 1 >= args.length) throw new Error(`missing required option --${name}`);
  return args[index + 1];
};

const container = option('container');
const schema = validateSchemaName(option('schema'));

const budget = createDeadline();
const transport = createMysqlTransport({ container, schema, budget });
if (!transport.schemaExists()) {
  console.log(JSON.stringify({ ok: false, schema, reason: 'schema-missing: run environment prep first' }));
  process.exit(2);
}

const report = await runMysqlFixture(transport.query, transport.execute, schema, { budget });
console.log(JSON.stringify(report));
process.exit(report.ok ? 0 : 1);
