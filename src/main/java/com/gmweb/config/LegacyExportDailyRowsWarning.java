package com.gmweb.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 启动提示（QUOTA-GOVERNANCE R2 §10 QG-0）：遗留键 {@code app.data-platform.export.daily-rows} 不再决定
 * 平台导出日额度上限，裁决值只来自 {@code platform_export_settings} 单行。显式非缺省配置只输出一条
 * WARN，不阻断启动、不参与裁决，也不作为回退值。该键仍服务于 {@code ExecutionLimits} 的启动自洽校验。
 */
@Component
public class LegacyExportDailyRowsWarning {
  static final String LEGACY_KEY = "app.data-platform.export.daily-rows";
  static final long BUILT_IN_DEFAULT = 1_000_000L;
  private static final Logger log = LoggerFactory.getLogger(LegacyExportDailyRowsWarning.class);

  private final long configuredDailyRows;

  public LegacyExportDailyRowsWarning(
      @Value("${app.data-platform.export.daily-rows:1000000}") long configuredDailyRows) {
    this.configuredDailyRows = configuredDailyRows;
  }

  @PostConstruct
  void warnIfOverridden() {
    if (configuredDailyRows == BUILT_IN_DEFAULT) return;
    log.warn(
        "{}={} 不再决定平台导出日额度上限：裁决值来自数据库"
            + " platform_export_settings.daily_default_rows；该键仅保留 ExecutionLimits 启动自洽校验。",
        LEGACY_KEY,
        configuredDailyRows);
  }
}
