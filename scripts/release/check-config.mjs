import { URL } from 'node:url';

const environment = process.env;
const errors = [];

function verify(name, message, test) {
  if (!test(environment[name] ?? '')) errors.push(`${name}: ${message}`);
}

const hasValue = (value) => Boolean(value.trim());
const nonDefault = (placeholder) => (value) => hasValue(value) && value !== placeholder;
const enabled = (name) => ['true', 'on', 'yes', '1'].includes(environment[name]?.trim().toLowerCase());

verify('PROD_DATABASE_URL', '需要 MySQL JDBC 连接地址', (value) =>
  /^jdbc:mysql(?::(?:loadbalance|replication))?:\/\//.test(value),
);
verify('PROD_DATABASE_USERNAME', '需要数据库运行账户', hasValue);
verify('PROD_DATABASE_PASSWORD', '需要非默认数据库密码', nonDefault('change-me'));
verify(
  'JWT_SECRET',
  '需要至少 32 个字符的非默认密钥',
  (value) => value.length >= 32 && nonDefault('change-this-secret-key-at-least-32-bytes-long')(value),
);
verify('REMOTE_SIGNING_SECRET', '需要非默认签名密钥', nonDefault('change-me'));
verify('EXPORT_APPROVAL_RULES_VERSION', '需要显式提供已批准的规则版本', hasValue);
verify(
  'APP_DATA_PLATFORM_ENCRYPTION_KEY',
  '需要 Base64 编码的 32 字节密钥',
  (value) => /^[A-Za-z0-9+/]{43}=?$/.test(value) && Buffer.from(value, 'base64').length === 32,
);

if (enabled('BOOTSTRAP_ADMIN_ENABLED')) {
  verify('BOOTSTRAP_ADMIN_USERNAME', '需要以字母开头的 3–100 位有效账户名', (value) =>
    /^[a-z][a-z0-9_.-]{2,99}$/i.test(value),
  );
  verify('BOOTSTRAP_ADMIN_PASSWORD', '需要至少 12 个字符的独立密码', (value) => hasValue(value) && value.length >= 12);
}

if (enabled('OIDC_ENABLED')) {
  function validOidcUrl(value, callbackPath) {
    const url = URL.parse(value);
    if (!url || url.username || url.password || url.search || url.hash) return false;
    const loopback =
      enabled('OIDC_ALLOW_LOOPBACK') && url.protocol === 'http:' && ['127.0.0.1', '[::1]'].includes(url.hostname);
    return (url.protocol === 'https:' || loopback) && (!callbackPath || url.pathname === callbackPath);
  }

  verify('OIDC_ISSUER', '需要可信签发方 HTTPS 地址', (value) => validOidcUrl(value));
  verify('OIDC_CLIENT_ID', '需要身份提供方的客户端 ID', hasValue);
  verify('OIDC_REDIRECT_URI', '需要使用固定回调路径的 HTTPS 地址', (value) =>
    validOidcUrl(value, '/api/auth/oidc/callback/gmweb'),
  );
}

if (errors.length) {
  process.stderr.write(`生产配置检查发现 ${errors.length} 项问题\n${errors.join('\n')}\n`);
  process.exitCode = 1;
} else {
  process.stdout.write('生产配置静态检查通过。连接性和存储由部署验收验证。\n');
}
