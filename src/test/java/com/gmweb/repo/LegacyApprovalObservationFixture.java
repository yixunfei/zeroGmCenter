package com.gmweb.repo;

import com.gmweb.security.TenantContext;
import com.gmweb.service.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.springframework.context.annotation.*;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Real JDBC and Spring proxies, with a fault hook that never supplies fabricated rows. */
final class LegacyApprovalObservationFixture implements AutoCloseable {
  final AnnotationConfigApplicationContext context;
  final JdbcTemplate jdbc;
  final PlatformTransactionManager tx;
  final LegacyApprovalEventObserver observer;
  final ProbedParents parents;
  final AtomicBoolean fail = new AtomicBoolean();
  final AtomicReference<TenantContext.Snapshot> seenTenant = new AtomicReference<>();
  final AtomicBoolean cleanSecurity = new AtomicBoolean();
  final AtomicBoolean freshReadOnly = new AtomicBoolean();

  @Configuration @EnableTransactionManagement
  static class Transactions {}

  class ProbedParents extends LegacyApprovalObservationStore {
    ProbedParents(JdbcTemplate jdbc) { super(jdbc); }
    @Override public java.util.Optional<Parent> parent(long tenant, long run) {
      seenTenant.set(TenantContext.snapshot());
      cleanSecurity.set(SecurityContextHolder.getContext().getAuthentication() == null);
      freshReadOnly.set(TransactionSynchronizationManager.isActualTransactionActive()
          && TransactionSynchronizationManager.isCurrentTransactionReadOnly());
      if (fail.get()) throw new DataAccessResourceFailureException("test-only storage fault");
      return super.parent(tenant, run);
    }
  }

  LegacyApprovalObservationFixture(DataSource ds, boolean mysql) {
    this(ds, mysql, new DataSourceTransactionManager(ds));
  }
  LegacyApprovalObservationFixture(DataSource ds, boolean mysql, PlatformTransactionManager transactionManager) {
    jdbc = new JdbcTemplate(ds);
    tx = transactionManager;
    parents = new ProbedParents(jdbc);
    var reads = new LegacyExportApprovalReadStore(jdbc, mysql);
    context = new AnnotationConfigApplicationContext();
    context.register(Transactions.class);
    context.registerBean(PlatformTransactionManager.class, () -> tx);
    context.registerBean(LegacyApprovalObservationReader.class, () -> new LegacyApprovalObservationReader(reads, parents));
    context.registerBean(LegacyApprovalEventObserver.class,
        () -> new LegacyApprovalEventObserver(context.getBean(LegacyApprovalObservationReader.class)));
    context.refresh();
    observer = context.getBean(LegacyApprovalEventObserver.class);
    String timestamp = mysql ? "TIMESTAMP(6) NULL" : "TIMESTAMP WITH TIME ZONE";
    jdbc.execute("CREATE TABLE export_jobs(id BIGINT PRIMARY KEY,tenant_id BIGINT,status VARCHAR(30),approval_state VARCHAR(30),created_at "
        + timestamp + ",approval_decided_at " + timestamp + ",approval_valid_until " + timestamp + ",requested_by VARCHAR(100))");
    jdbc.execute("CREATE TABLE scheduled_jobs(id BIGINT PRIMARY KEY,tenant_id BIGINT,task_type VARCHAR(30),game_id BIGINT,environment_id BIGINT)");
    jdbc.execute("CREATE TABLE scheduled_job_runs(id BIGINT PRIMARY KEY,tenant_id BIGINT,job_id BIGINT,status VARCHAR(30),related_entity_type VARCHAR(30),related_entity_id BIGINT,cancel_requested VARCHAR(100),attempt_count INT,retry_count INT)");
    jdbc.execute("CREATE TABLE audit_logs(id BIGINT PRIMARY KEY)");
    jdbc.execute("CREATE TABLE scheduled_run_once_events(id BIGINT PRIMARY KEY)");
    reset();
  }
  void reset() {
    for (String table : List.of("scheduled_job_runs", "scheduled_jobs", "export_jobs", "audit_logs", "scheduled_run_once_events"))
      jdbc.update("DELETE FROM " + table);
    jdbc.update("INSERT INTO scheduled_jobs VALUES(10,41,'EXPORT',71,72)");
    jdbc.update("INSERT INTO export_jobs VALUES(20,41,'PENDING_APPROVAL','PENDING',CURRENT_TIMESTAMP,NULL,NULL,'owner')");
    jdbc.update("INSERT INTO scheduled_job_runs VALUES(30,41,10,'SUBMITTED','EXPORT',20,NULL,3,4)");
    fail.set(false);
  }
  LegacyApprovalHint parent(LegacyApprovalHint.Kind kind, LegacyApprovalHint.Outcome outcome, Long anchor) {
    return new LegacyApprovalHint(41, kind, null, 30L, 10L, anchor, LegacyApprovalHint.Change.UPDATED_ONE, outcome);
  }
  LegacyApprovalHint child(LegacyApprovalHint.Kind kind, LegacyApprovalHint.Outcome outcome) {
    return LegacyApprovalHint.child(41, 20, kind, outcome);
  }
  void childState(String status, String approval) {
    jdbc.update("UPDATE export_jobs SET status=?,approval_state=? WHERE id=20", status, approval);
  }
  void parentState(String status) { jdbc.update("UPDATE scheduled_job_runs SET status=? WHERE id=30", status); }
  Object snapshot() {
    return List.of(jdbc.queryForList("SELECT * FROM export_jobs ORDER BY id"),
        jdbc.queryForList("SELECT * FROM scheduled_jobs ORDER BY id"),
        jdbc.queryForList("SELECT * FROM scheduled_job_runs ORDER BY id"),
        jdbc.queryForList("SELECT * FROM audit_logs"), jdbc.queryForList("SELECT * FROM scheduled_run_once_events"));
  }
  @Override public void close() { context.close(); TenantContext.clear(); SecurityContextHolder.clearContext(); }
}
