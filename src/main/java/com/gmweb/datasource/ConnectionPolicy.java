package com.gmweb.datasource;

import com.gmweb.remote.RemoteUrlPolicy;
import com.gmweb.repo.RemoteConnectionRepository;
import org.springframework.stereotype.Component;

@Component
public class ConnectionPolicy {
  private final RemoteUrlPolicy urls;
  private final RemoteConnectionRepository remotes;
  public ConnectionPolicy(RemoteUrlPolicy urls, RemoteConnectionRepository remotes) {
    this.urls = urls;
    this.remotes = remotes;
  }
  public void validate(ConnectionSettings settings, long tenant) {
    if (settings == null || settings.databaseType() == null) throw new IllegalArgumentException("请选择数据源类型");
    if (settings.timeoutSeconds() < 1 || settings.timeoutSeconds() > 30)
      throw new IllegalArgumentException("连接超时必须为 1–30 秒");
    if (settings.databaseType() == ConnectorType.HTTP_JSON) {
      if (settings.remoteConnectionId() == null || remotes.findByTenantIdAndId(tenant, settings.remoteConnectionId()).filter(x -> x.isEnabled()).isEmpty())
        throw new IllegalArgumentException("请选择当前企业内已启用的 API 连接");
      return;
    }
    if (settings.host() == null || !settings.host().matches("[A-Za-z0-9.:-]{1,253}")
        || settings.port() == null || settings.port() < 1 || settings.port() > 65535)
      throw new IllegalArgumentException("主机或端口格式不正确");
    identifier(settings.databaseName(), "数据库/索引");
    if (settings.authDatabase() != null && !settings.authDatabase().isBlank()) identifier(settings.authDatabase(), "认证数据库");
    if (settings.username() == null || settings.username().isBlank() || settings.username().length() > 128)
      throw new IllegalArgumentException("请填写只读账号");
    urls.validate(settings.endpoint());
  }
  public static String identifier(String value, String label) {
    if (value == null || !value.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}"))
      throw new IllegalArgumentException(label + "必须是已登记的有效名称");
    return value;
  }
}
