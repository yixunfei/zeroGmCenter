package com.gmweb.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.hibernate.Version;
import org.hibernate.resource.jdbc.internal.AbstractLogicalConnectionImplementor;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;

/** Suppresses framework diagnostics only while this thread executes a recipient preparation. */
final class LegacyApprovalRecipientDiagnostics implements AutoCloseable {
  private static final String CONNECTION_LOGGER = AbstractLogicalConnectionImplementor.class.getName();
  private static final ThreadLocal<LegacyApprovalRecipientDiagnostics> CURRENT = new ThreadLocal<>();
  private static final Object MONITOR = new Object();
  private static final TurboFilter FILTER = new TurboFilter() {
    @Override public FilterReply decide(Marker marker, Logger logger, Level level, String format,
        Object[] parameters, Throwable failure) {
      LegacyApprovalRecipientDiagnostics scope = CURRENT.get();
      if (scope == null) return FilterReply.NEUTRAL;
      String name = logger.getName();
      if (name.equals(CONNECTION_LOGGER) && level == Level.DEBUG) {
        // JBoss Logging asks SLF4J for enablement before forwarding the actual event.
        if (format == null && parameters == null && failure == null) {
          scope.connectionDebugChecked = true;
          return FilterReply.ACCEPT;
        }
        // In Hibernate 6.5.3 this category's DEBUG events report suppressed connection failures.
        scope.failed = true;
        return FilterReply.DENY;
      }
      if (cleanupFailure(name, level, format)) scope.failed = true;
      return name.startsWith("org.hibernate.") || name.startsWith("org.springframework.jdbc.")
          || name.startsWith("org.springframework.orm.jpa.") || name.startsWith("org.springframework.transaction.")
          || name.startsWith("com.zaxxer.hikari.") || name.startsWith("org.h2.") || name.startsWith("com.mysql.")
          ? FilterReply.DENY : FilterReply.NEUTRAL;
    }
  };

  private final Thread owner = Thread.currentThread();
  private final LegacyApprovalRecipientDiagnostics previous;
  private boolean connectionDebugChecked;
  private boolean failed;

  private LegacyApprovalRecipientDiagnostics(LegacyApprovalRecipientDiagnostics previous) { this.previous = previous; }

  static LegacyApprovalRecipientDiagnostics open() {
    if (!"6.1.14".equals(org.springframework.core.SpringVersion.getVersion())
        || !"6.5.3.Final".equals(Version.getVersionString())
        || !(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) throw failed();
    synchronized (MONITOR) {
      if (!FILTER.isStarted()) { FILTER.setContext(context); FILTER.start(); }
      var filters = context.getTurboFilterList();
      if (!filters.contains(FILTER)) filters.add(0, FILTER);
      else if (filters.get(0) != FILTER) {
        filters.add(0, FILTER);
        filters.remove(filters.lastIndexOf(FILTER));
      }
    }
    var scope = new LegacyApprovalRecipientDiagnostics(CURRENT.get());
    CURRENT.set(scope);
    boolean bridgeAvailable = false;
    try {
      bridgeAvailable = org.jboss.logging.Logger.getLogger(CONNECTION_LOGGER).isDebugEnabled()
          && scope.connectionDebugChecked;
      if (!bridgeAvailable) throw failed();
      return scope;
    } finally {
      if (!bridgeAvailable) scope.close();
    }
  }

  @Override public void close() {
    if (Thread.currentThread() != owner || CURRENT.get() != this) throw failed();
    if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
    if (failed) {
      if (previous != null) previous.failed = true;
      throw failed();
    }
  }

  /** Spring 6.1 logs and suppresses these cleanup failures instead of propagating them. */
  private static boolean cleanupFailure(String name, Level level, String format) {
    if (format == null) return false;
    if (name.equals("org.springframework.jdbc.datasource.DataSourceUtils"))
      return format.equals("Could not reset JDBC Connection after transaction")
          || format.equals("Could not close JDBC Connection")
          || format.equals("Unexpected exception on closing JDBC Connection");
    if (name.equals("org.springframework.orm.jpa.EntityManagerFactoryUtils"))
      return format.equals("Failed to release JPA EntityManager");
    if (name.equals("org.springframework.transaction.support.TransactionSynchronizationUtils")
        && level.isGreaterOrEqual(Level.ERROR)
        && format.equals("TransactionSynchronization.afterCompletion threw exception")) return true;
    return level.isGreaterOrEqual(Level.ERROR) && (name.startsWith("org.hibernate.")
        || name.startsWith("org.springframework.orm.jpa.") || name.startsWith("org.springframework.transaction.")
        || name.startsWith("org.springframework.jdbc.") || name.startsWith("com.zaxxer.hikari."));
  }

  private static IllegalStateException failed() { return new IllegalStateException("Recipient preparation failed"); }
}
