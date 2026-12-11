import type { ConnectionSettings, ConnectorType } from '../types';
import { CONNECTORS } from '../types';
import { InputField } from '../components/Primitives';

export function ConnectorPicker({
  value,
  onChange,
}: {
  value: ConnectorType;
  onChange: (value: ConnectorType) => void;
}) {
  return (
    <div className="dp-connectors" role="group" aria-label="数据源类型">
      {(Object.entries(CONNECTORS) as [ConnectorType, (typeof CONNECTORS)[ConnectorType]][]).map(([type, item]) => (
        <button type="button" key={type} aria-pressed={value === type} onClick={() => onChange(type)}>
          <b>{item.label}</b>
          <span>{item.detail}</span>
        </button>
      ))}
    </div>
  );
}

export function DatabaseFields({
  value,
  onChange,
}: {
  value: ConnectionSettings;
  onChange: (patch: Partial<ConnectionSettings>) => void;
}) {
  return (
    <div className="dp-form-grid">
      <InputField label="主机">
        <input
          required
          value={value.host}
          onChange={(event) => onChange({ host: event.target.value })}
          placeholder="数据库主机或 IP"
        />
      </InputField>
      <InputField label="端口">
        <input
          required
          type="number"
          min={1}
          max={65535}
          value={value.port}
          onChange={(event) => onChange({ port: Number(event.target.value) })}
        />
      </InputField>
      <InputField label={value.databaseType === 'ELASTICSEARCH' ? '索引或别名' : '数据库名称'}>
        <input
          required
          value={value.databaseName}
          onChange={(event) => onChange({ databaseName: event.target.value })}
        />
      </InputField>
      <InputField label="只读账号">
        <input
          required
          autoComplete="off"
          value={value.username}
          onChange={(event) => onChange({ username: event.target.value })}
        />
      </InputField>
      {value.databaseType === 'MONGODB' && (
        <InputField label="认证数据库" hint="留空使用上面的数据库">
          <input
            value={value.authDatabase}
            onChange={(event) => onChange({ authDatabase: event.target.value })}
            placeholder="admin"
          />
        </InputField>
      )}
      <InputField label="请求超时（秒）">
        <input
          type="number"
          min={1}
          max={30}
          required
          value={value.timeoutSeconds}
          onChange={(event) => onChange({ timeoutSeconds: Number(event.target.value) })}
        />
      </InputField>
      <label className="dp-check">
        <input type="checkbox" checked={value.tls} onChange={(event) => onChange({ tls: event.target.checked })} />
        启用 TLS 并验证服务端证书
      </label>
      {value.databaseType === 'MYSQL' && !value.tls && (
        <label className="dp-check">
          <input
            type="checkbox"
            checked={value.allowPublicKeyRetrieval}
            onChange={(event) => onChange({ allowPublicKeyRetrieval: event.target.checked })}
          />
          允许获取 MySQL 认证公钥（仅可信网络）
        </label>
      )}
    </div>
  );
}
