package com.gmweb.datasource;

import jakarta.validation.constraints.*;

/** Non-secret connection settings. Business objects and queries belong to dataset bindings. */
public record ConnectionSettings(
    @NotNull ConnectorType databaseType,
    @Size(max = 253) String host,
    @Min(1) @Max(65535) Integer port,
    @Size(max = 128) String databaseName,
    @Size(max = 128) String username,
    @Size(max = 128) String authDatabase,
    boolean tls,
    boolean allowPublicKeyRetrieval,
    Long remoteConnectionId,
    @Min(1) @Max(30) int timeoutSeconds) {
  public String endpoint() {
    String hostname = host != null && host.contains(":") ? "[" + host + "]" : host;
    return (tls ? "https" : "http") + "://" + hostname + ":" + port;
  }
}
