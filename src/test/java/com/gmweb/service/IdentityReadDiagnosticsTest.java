package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class IdentityReadDiagnosticsTest {
  @Test void diagnosticScopeIsThreadLocalAndNestedScopeRestores() throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
    var connectionLogger = org.jboss.logging.Logger.getLogger(
        org.hibernate.resource.jdbc.internal.AbstractLogicalConnectionImplementor.class);
    Level previous = logger.getLevel();
    var output = new ListAppender<ILoggingEvent>(); output.start();
    logger.setLevel(Level.WARN); logger.addAppender(output);
    var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      assertFalse(connectionLogger.isDebugEnabled());
      try (var outer = LegacyApprovalRecipientDiagnostics.open()) {
        assertTrue(connectionLogger.isDebugEnabled());
        logger.warn("hidden-outer");
        try (var inner = LegacyApprovalRecipientDiagnostics.open()) {
          assertTrue(connectionLogger.isDebugEnabled());
          assertFalse(worker.submit(connectionLogger::isDebugEnabled).get(5, java.util.concurrent.TimeUnit.SECONDS));
          logger.warn("hidden-inner");
        }
        assertTrue(connectionLogger.isDebugEnabled());
        worker.submit(() -> logger.warn("other-thread")).get(5, java.util.concurrent.TimeUnit.SECONDS);
        logger.warn("hidden-after-inner");
      }
      assertFalse(connectionLogger.isDebugEnabled());
      logger.warn("restored");
      assertEquals(List.of("other-thread", "restored"),
          output.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
    } finally {
      worker.shutdownNow(); assertTrue(worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
      logger.detachAppender(output); logger.setLevel(previous); output.stop();
    }
  }

  @Test void actualPermissionFailureDoesNotEmitSqlOrCauseAndLoggingRecovers() throws Exception {
    try (var f = new IdentityReadFixture(false)) {
      f.seed(930, 1); f.assign(1, 930); f.configure(930);
      List<Logger> loggers = List.of(
          (Logger) LoggerFactory.getLogger("org.hibernate.engine.jdbc.spi.SqlExceptionHelper"),
          (Logger) LoggerFactory.getLogger("org.hibernate.SQL"),
          (Logger) LoggerFactory.getLogger("org.hibernate.orm.jdbc.bind"),
          (Logger) LoggerFactory.getLogger("org.springframework.jdbc.core.JdbcTemplate"));
      List<Level> previous = loggers.stream().map(Logger::getLevel).toList();
      Thread preparingThread = Thread.currentThread();
      var output = new ListAppender<ILoggingEvent>() {
        @Override protected void append(ILoggingEvent event) {
          // Scheduled work can use the same loggers outside the preparation scope.
          if (Thread.currentThread() == preparingThread) super.append(event);
        }
      };
      output.start();
      for (Logger logger : loggers) { logger.setLevel(Level.TRACE); logger.addAppender(output); }
      try {
        int before = f.source.permissionQueries.get();
        f.beforeAuthorization = () -> {
          try { f.revokeSelect("permissions"); }
          catch (java.sql.SQLException e) { throw new IllegalStateException("fixture failure"); }
        };
        var result = f.prepare();
        assertEquals(LegacyApprovalRecipients.Status.PREPARE_FAILED, result.status());
        assertTrue(f.source.permissionQueries.get() > before);
        assertTrue(output.list.isEmpty(), "scoped framework logs must not contain SQL, parameters or causes");
        assertTrue(result.recipients().references().isEmpty());
        assertTrue(result.authorizedReferences().isEmpty());
        loggers.get(0).warn("outside-scope-witness");
        assertEquals(1, output.list.size(), "logging must be restored for subsequent work");
        assertEquals("outside-scope-witness", output.list.get(0).getFormattedMessage());
      } finally {
        f.beforeAuthorization = null;
        f.grantSelect("permissions");
        for (int i = 0; i < loggers.size(); i++) {
          loggers.get(i).detachAppender(output); loggers.get(i).setLevel(previous.get(i));
        }
        output.stop();
      }
    }
  }
}
