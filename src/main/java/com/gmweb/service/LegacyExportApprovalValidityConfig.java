package com.gmweb.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Optional legacy approval TTL; invalid configured values stop application startup. */
@Component
public class LegacyExportApprovalValidityConfig {
  public static final String PROPERTY =
      "app.platform.export.legacy.approval-validity-seconds";

  private final Long seconds;

  public LegacyExportApprovalValidityConfig(
      @Value("${" + PROPERTY + ":}") String configuredSeconds) {
    this.seconds = parse(configuredSeconds);
  }

  /** Null means PD-5 is disabled; a positive value is evaluated by the database. */
  public Long seconds() {
    return seconds;
  }

  private static Long parse(String configured) {
    if (configured == null || configured.isBlank()) return null;
    final long value;
    try {
      value = Long.parseLong(configured.trim());
    } catch (NumberFormatException failure) {
      throw new IllegalStateException(PROPERTY + " must be a positive integer", failure);
    }
    if (value <= 0) {
      throw new IllegalStateException(PROPERTY + " must be positive; zero and negatives are invalid");
    }
    return value;
  }
}
