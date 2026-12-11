package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hibernate.resource.jdbc.internal.AbstractLogicalConnectionImplementor;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class IdentityReadCleanupTest {
  @Test void h2AutoCommitResetAfterCommitDiscardsBinding() throws Exception {
    checkAutoCommitReset(false);
  }

  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
  @Test void mysqlAutoCommitResetAfterCommitDiscardsBinding() throws Exception {
    checkAutoCommitReset(true);
  }

  private static void checkAutoCommitReset(boolean mysql) throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(AbstractLogicalConnectionImplementor.class);
    assertFalse(logger.isDebugEnabled(), "the framework logger must use the default effective level");
    try (var f = eligibleFixture(mysql);
         var caller = new BackgroundExecutionContext(2L, 3L, 4L, "outer-caller")) {
      var tenant = TenantContext.snapshot();
      var security = SecurityContextHolder.getContext();
      new TransactionTemplate(f.tx).executeWithoutResult(status -> {
        int outerSession = f.session();
        var resources = Map.copyOf(TransactionSynchronizationManager.getResourceMap());
        var baseline = f.prepare();
        assertEligibleBinding(baseline);

        var output = new ListAppender<ILoggingEvent>();
        output.start();
        logger.addAppender(output);
        LegacyApprovalRecipientReader.RoutePreparation result;
        try {
          f.beforeIdentity = () -> f.source.failAutoCommitReset.set(true);
          result = f.prepare();
          assertFalse(f.source.failAutoCommitReset.get(),
              "setAutoCommit(true) must throw on the reader connection after its successful commit");
          assertTrue(output.list.isEmpty(), "the Hibernate reset diagnostic must stay inside the scope");
        } finally {
          f.beforeIdentity = null;
          logger.detachAppender(output);
          output.stop();
        }
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(resources, TransactionSynchronizationManager.getResourceMap());
        assertEquals(outerSession, f.session());
        assertEquals(tenant, TenantContext.snapshot());
        assertSame(security, SecurityContextHolder.getContext());
        assertFalse(logger.isDebugEnabled());
        assertFailed(result);
        assertNull(result.routeSnapshot());
        assertEquals("LegacyApprovalRoutePreparation", result.toString());
        assertEquals("LegacyApprovalRecipients[status=PREPARE_FAILED, references=0]", result.recipients().toString());

        var recovered = f.prepare();
        assertEligibleBinding(recovered);
        assertTrue(baseline.authorizedReferences().get(0).businessIncarnation()
            .equals(recovered.authorizedReferences().get(0).businessIncarnation()), "binding changed after cleanup");
      });
    }
  }

  private static void assertEligibleBinding(LegacyApprovalRecipientReader.RoutePreparation result) {
    assertEquals(LegacyApprovalRecipients.Status.ELIGIBLE, result.status());
    assertEquals(1, result.recipients().references().size());
    assertEquals(1, result.authorizedReferences().size());
    assertSame(result.recipients().references().get(0), result.authorizedReferences().get(0).reference());
  }

  @Test void earlierLoggingFilterCannotHideAConnectionResetFailure() throws Exception {
    var context = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
    var blocker = new ch.qos.logback.classic.turbo.TurboFilter() {
      @Override public ch.qos.logback.core.spi.FilterReply decide(org.slf4j.Marker marker,
          ch.qos.logback.classic.Logger logger, ch.qos.logback.classic.Level level,
          String format, Object[] parameters, Throwable error) {
        return logger.getName().equals("org.springframework.jdbc.datasource.DataSourceUtils")
            ? ch.qos.logback.core.spi.FilterReply.DENY : ch.qos.logback.core.spi.FilterReply.NEUTRAL;
      }
    };
    blocker.setContext(context); blocker.start(); context.getTurboFilterList().add(0, blocker);
    try { checkPhysicalReset(false); }
    finally { context.getTurboFilterList().remove(blocker); blocker.stop(); }
  }

  @Test void afterCompletionExceptionCannotExposeEligibleResult() throws Exception {
    try (var f = eligibleFixture()) {
      var once = new AtomicBoolean();
      f.afterAuthorization = () -> {
        if (once.compareAndSet(false, true)) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override public void afterCompletion(int status) { throw new IllegalStateException("private completion failure"); }
        });
      };
      assertFailed(f.prepare());
      f.afterAuthorization = null;
      assertEquals(LegacyApprovalRecipients.Status.ELIGIBLE, f.prepare().status());
    }
  }

  @Test void physicalConnectionResetExceptionCannotExposeEligibleResult() throws Exception {
    checkPhysicalReset(false);
  }

  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
  @Test void mysqlPhysicalConnectionResetExceptionCannotExposeEligibleResult() throws Exception {
    checkPhysicalReset(true);
  }

  private static void checkPhysicalReset(boolean mysql) throws Exception {
    try (var f = eligibleFixture(mysql)) {
      var once = new AtomicBoolean();
      f.afterAuthorization = () -> {
        if (once.compareAndSet(false, true)) f.source.failIsolationReset.set(true);
      };
      assertFailed(f.prepare());
      assertFalse(f.source.failIsolationReset.get(), "the actual reset must have failed");
      f.afterAuthorization = null;
      assertEquals(LegacyApprovalRecipients.Status.ELIGIBLE, f.prepare().status());
    }
  }

  private static IdentityReadFixture eligibleFixture() throws Exception {
    return eligibleFixture(false);
  }

  private static IdentityReadFixture eligibleFixture(boolean mysql) throws Exception {
    var f = new IdentityReadFixture(mysql, mysql);
    try { f.seed(940, 1); f.assign(1, 940); f.configure(940); return f; }
    catch (Exception | Error failure) { f.close(); throw failure; }
  }

  private static void assertFailed(LegacyApprovalRecipientReader.RoutePreparation result) {
    assertEquals(LegacyApprovalRecipients.Status.PREPARE_FAILED, result.status());
    assertTrue(result.recipients().references().isEmpty());
    assertTrue(result.authorizedReferences().isEmpty());
    assertFalse(result.toString().contains("private"));
  }
}
