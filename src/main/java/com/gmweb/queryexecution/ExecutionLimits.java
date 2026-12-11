package com.gmweb.queryexecution;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record ExecutionLimits(
    @Value("${app.data-platform.export.max-rows:100000}") long rows,
    @Value("${app.data-platform.export.max-bytes:50000000}") long bytes,
    @Value("${app.data-platform.export.daily-rows:1000000}") long dailyRows,
    @Value("${app.data-platform.export.retention-seconds:86400}") long retentionSeconds) {
  public ExecutionLimits {
    if (rows < 1
        || rows > 10_000_000
        || bytes < 1024
        || bytes > 1_000_000_000
        || dailyRows < rows
        || retentionSeconds < 60)
      throw new IllegalArgumentException("Invalid dataset execution limits");
  }
}
