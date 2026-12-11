package com.gmweb.datasource.http;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.service.SecretProvider;
import org.springframework.stereotype.Component;

@Component
public class HttpDataConnector implements DataConnector {
  private final RemoteConnectionRepository remotes;
  private final RemoteHttpClient http;
  private final SecretProvider secrets;
  public HttpDataConnector(RemoteConnectionRepository remotes, RemoteHttpClient http, SecretProvider secrets) {
    this.remotes = remotes; this.http = http; this.secrets = secrets;
  }
  @Override public ConnectorType type() { return ConnectorType.HTTP_JSON; }
  @Override public Capability capability() {
    return new Capability(type(), "HTTP API", true, false, false, false, true,
        "复用已登记的 API 连接；点选响应字段。当前预览仅代表该次 API 响应");
  }
  @Override public Session open(ConnectionSettings settings, String password, long tenant) {
    return new HttpDataSession(settings, tenant, remotes, http, secrets);
  }
}
