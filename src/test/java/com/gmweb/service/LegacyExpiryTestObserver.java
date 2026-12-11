package com.gmweb.service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Test-only outer proxy observer; production has no expiry transaction hooks. */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class LegacyExpiryTestObserver {
  private final List<Long> connectionIds = new ArrayList<>();
  private final List<String> sqlPhases = new ArrayList<>();
  private final List<String> observations = new ArrayList<>();
  private volatile long observedJobId = -1;
  private volatile Thread observedThread;
  private Boolean beforeActual;
  private Boolean autoCommit;

  @Before("execution(* com.gmweb.service.LegacyExportApprovalExpiryService.expireIfDue(..)) && args(tenantId, jobId)")
  void beforeExpiryProxy(long tenantId, long jobId) {
    if (jobId != observedJobId || Thread.currentThread() != observedThread) return;
    beforeActual = TransactionSynchronizationManager.isActualTransactionActive();
  }

  void observeJob(long jobId) {
    observedThread = Thread.currentThread();
    observedJobId = jobId;
  }

  boolean accepts(long jobId) {
    return jobId == observedJobId && Thread.currentThread() == observedThread;
  }

  /** H2 test-only SESSION_ID sampling on the connection owned by this Spring transaction. */
  synchronized void recordConnection(DataSource source) throws SQLException {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new AssertionError("expiry SQL/audit must run in an active transaction");
    }
    Connection connection = DataSourceUtils.getConnection(source);
    try {
      if (autoCommit == null) autoCommit = connection.getAutoCommit();
      try (Statement statement = connection.createStatement(); ResultSet result =
          statement.executeQuery("SELECT SESSION_ID()")) {
        if (!result.next()) throw new AssertionError("missing H2 connection identity");
        connectionIds.add(result.getLong(1));
        observations.add(Thread.currentThread().getName() + " connection=" + result.getLong(1)
            + " phases=" + sqlPhases);
      }
    } finally {
      DataSourceUtils.releaseConnection(connection, source);
    }
  }

  synchronized void recordPhase(String phase) {
    sqlPhases.add(phase);
  }

  synchronized List<String> sqlPhases() {
    return List.copyOf(sqlPhases);
  }

  synchronized boolean sameManagedConnection() {
    return connectionIds.size() == 3 && connectionIds.stream().distinct().count() == 1;
  }

  synchronized List<String> observations() {
    return List.copyOf(observations);
  }

  Boolean beforeActual() { return beforeActual; }
  Boolean autoCommit() { return autoCommit; }

  synchronized void reset() {
    beforeActual = null;
    autoCommit = null;
    connectionIds.clear();
    sqlPhases.clear();
    observations.clear();
    observedJobId = -1;
    observedThread = null;
  }
}
