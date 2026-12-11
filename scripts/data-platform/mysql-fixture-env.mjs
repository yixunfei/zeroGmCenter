// Environment/account preparation is separate from fixture table execution.
import { spawnSync } from 'node:child_process';
import { createDeadline } from './mysql-fixture-budget.mjs';
import { validateTemporarySchema } from './mysql-fixture-policy.mjs';

export function runProcess(command, args, input, { timeout = 120000 } = {}) {
  const result = spawnSync(command, args, {
    encoding: 'utf8',
    input,
    timeout,
    maxBuffer: 16 * 1024 * 1024,
    windowsHide: true,
  });
  return {
    status: result.status,
    stdout: result.stdout ?? '',
    stderr: result.stderr ?? '',
    timedOut: result.error?.code === 'ETIMEDOUT' || result.signal === 'SIGTERM',
    // A command that never started (spawn failure such as a missing binary) provably sent
    // nothing to the database; a signal-terminated process leaves the server outcome unknown.
    startError:
      result.error && result.error.code !== 'ETIMEDOUT' && !result.signal
        ? (result.error.code ?? 'spawn-failed')
        : null,
  };
}

const SECRET_MARKER = '-- MYSQL_READER_SECRET';
const validateReaderUser = (user) => {
  if (user !== 'gm_reader' && !/^h04_fx_[a-z0-9_]{1,24}$/.test(user)) throw new Error('unauthorized reader account');
};
// H04-MYSQL-NUMERIC-READ / R3: exclusive CREATE runs as its own statement batch so that an
// exit-0 result proves THIS run created the account (ownership can be journaled immediately),
// before any later GRANT can fail. exclusive=true is the only mode used for slice readers;
// CREATE IF NOT EXISTS stays limited to the shared gm_reader env prep.
export function readerCreateSql({ user, exclusive = true } = {}) {
  validateReaderUser(user);
  return `SET SESSION sql_mode = '';
${SECRET_MARKER}
SET @fixture_account_sql = CONCAT('CREATE USER ${exclusive ? '' : 'IF NOT EXISTS '}''${user}''@''%'' IDENTIFIED BY ', QUOTE(@fixture_secret));
PREPARE fixture_account_stmt FROM @fixture_account_sql;
EXECUTE fixture_account_stmt;
DEALLOCATE PREPARE fixture_account_stmt;
`;
}
// H04-MYSQL-NUMERIC-READ / R3: GRANT is a separate phase after the exclusive CREATE was
// confirmed and journaled, so a GRANT failure can never leave an unregistered reader behind.
export function readerGrantSql({ user, schema }) {
  validateReaderUser(user);
  if (schema !== 'game') validateTemporarySchema(schema);
  return `GRANT SELECT, SHOW VIEW ON ${schema}.* TO '${user}'@'%';`;
}
export function readerAccountSql({ user = 'gm_reader', schema = 'game', exclusive = false, grant = true } = {}) {
  if (schema !== 'game') validateTemporarySchema(schema);
  return readerCreateSql({ user, exclusive }) + (grant ? readerGrantSql({ user, schema }) : '');
}
export const mysqlEnvPrepSql = () =>
  `CREATE DATABASE IF NOT EXISTS game;
CREATE DATABASE IF NOT EXISTS gmweb;
${readerAccountSql()}`;

export function adminShell(sql) {
  // Only hex characters enter SQL substitution. Secret bytes never enter argv.
  const parts = sql.split(SECRET_MARKER);
  if (parts.length > 2) throw new Error('duplicate reader secret marker');
  const setup = ['set -eu', 'admin_password="$(cat /run/secrets/mysql_admin)"', 'export MYSQL_PWD="$admin_password"'];
  const body = ["cat <<'GMFIX'", parts[0], 'GMFIX'];
  if (parts.length === 2) {
    setup.push(
      'reader="$(cat /run/secrets/mysql_reader)"',
      'reader_hex=$(printf \'%s\' "$reader" | od -An -v -tx1 | tr -d " \\n")',
      'test -n "$reader_hex" || exit 31',
    );
    body.push(
      'printf "SET @fixture_secret=CONVERT(0x%s USING utf8mb4);\\n" "$reader_hex"',
      "cat <<'GMFIX'",
      parts[1],
      'GMFIX',
    );
  }
  return [...setup, '{', ...body, '} | mysql --batch --raw -u root'].join('\n');
}

// Outcome facts attached to admin-boundary failures. Classifications come ONLY from the real
// call boundary, never from error-string matching:
// - NOT_STARTED: the budget precheck rejected the call, or the command could not start, so the
//   statement was provably never dispatched (zero server-side attempts).
// - UNKNOWN: the command was dispatched but no success acknowledgement was received (timeout,
//   non-zero exit, signal) — the server-side outcome cannot be proven either way.
// A dispatched command that succeeds is confirmed by onSuccess; a post-confirmation deadline
// failure is the caller's CLEANED+late path, never re-classified here.
export function adminSql(
  container,
  sql,
  label = 'admin',
  { budget = createDeadline(), run = runProcess, onSuccess } = {},
) {
  let timeout;
  try {
    timeout = budget.timeout(120000, label);
  } catch (error) {
    throw Object.assign(error, { outcome: 'NOT_STARTED' });
  }
  const result = run('docker', ['exec', '-i', container, 'sh'], adminShell(sql), { timeout });
  if (result.timedOut)
    throw Object.assign(new Error(`${label}: timed out; resource outcome may be uncertain`), { outcome: 'UNKNOWN' });
  if (result.startError)
    throw Object.assign(new Error(`${label}: command could not be started: ${result.startError}`), {
      outcome: 'NOT_STARTED',
    });
  if (result.status !== 0)
    throw Object.assign(new Error(`${label}: exit ${result.status}; database output suppressed`), {
      outcome: 'UNKNOWN',
    });
  // Register ownership before checking whether the completed command crossed the deadline.
  onSuccess?.();
  budget.check(label);
  return result;
}
export const createScenarioSchemaSql = (schema) => `CREATE SCHEMA ${validateTemporarySchema(schema)};`;
export const dropScenarioSchemaSql = (schema) => `DROP SCHEMA ${validateTemporarySchema(schema)};`;
