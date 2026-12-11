package com.gmweb.config;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** 疑问（QUOTA-GOVERNANCE R2 §10 QG-0）：遗留 daily-rows 的非缺省配置是否只告警、不参与裁决？ */
class LegacyExportDailyRowsWarningTest {

  @Test
  void warnsWhenLegacyKeyIsExplicitlyOverridden() {
    ListAppender<ILoggingEvent> appender = attach();
    try {
      new LegacyExportDailyRowsWarning(600L).warnIfOverridden();

      assertThat(appender.list).hasSize(1);
      ILoggingEvent event = appender.list.get(0);
      assertThat(event.getLevel()).isEqualTo(Level.WARN);
      assertThat(event.getFormattedMessage())
          .contains(LegacyExportDailyRowsWarning.LEGACY_KEY)
          .contains("platform_export_settings")
          .contains("不再决定");
    } finally {
      detach(appender);
    }
  }

  @Test
  void staysSilentAtTheBuiltInDefault() {
    ListAppender<ILoggingEvent> appender = attach();
    try {
      new LegacyExportDailyRowsWarning(LegacyExportDailyRowsWarning.BUILT_IN_DEFAULT)
          .warnIfOverridden();

      assertThat(appender.list).isEmpty();
    } finally {
      detach(appender);
    }
  }

  private ListAppender<ILoggingEvent> attach() {
    Logger logger = (Logger) LoggerFactory.getLogger(LegacyExportDailyRowsWarning.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    return appender;
  }

  private void detach(ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(LegacyExportDailyRowsWarning.class))
        .detachAppender(appender);
  }
}
