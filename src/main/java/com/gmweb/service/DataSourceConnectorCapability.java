package com.gmweb.service;

import java.util.List;
import java.util.Map;

/** Describes what a connector can actually do in this application build. */
public record DataSourceConnectorCapability(
    String databaseType,
    String displayName,
    String protocol,
    boolean executable,
    boolean readOnly,
    boolean healthCheck,
    String status,
    String availability,
    String reason) {

  public Map<String, Object> asMap() {
    return Map.of(
        "databaseType", databaseType,
        "displayName", displayName,
        "protocol", protocol,
        "executable", executable,
        "readOnly", readOnly,
        "healthCheck", healthCheck,
        "status", status,
        "availability", availability,
        "reason", reason == null ? "" : reason);
  }

  public boolean available() { return executable && "AVAILABLE".equals(availability); }
}
