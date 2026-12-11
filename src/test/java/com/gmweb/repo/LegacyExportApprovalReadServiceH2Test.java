package com.gmweb.repo;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportApprovalReadService;
import com.gmweb.service.LegacyExportApprovalReadService.Request;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class LegacyExportApprovalReadServiceH2Test {
  @Configuration @EnableTransactionManagement static class TxConfig {}

  /** Checks the actual JDBC connection at statement preparation, not just an annotation. */
  static final class ObservedDataSource extends AbstractDataSource {
    private final DataSource delegate;
    boolean observing;
    Connection connection;
    int statements;
    ObservedDataSource(DataSource delegate) { this.delegate = delegate; }
    void beginObservation() { observing = true; connection = null; statements = 0; }
    void endObservation() { observing = false; assertThat(statements).isGreaterThan(0); }
    @Override public Connection getConnection() throws SQLException { return wrap(delegate.getConnection()); }
    @Override public Connection getConnection(String user, String password) throws SQLException {
      return wrap(delegate.getConnection(user, password));
    }
    private Connection wrap(Connection actual) {
      return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
          (proxy, method, args) -> {
            if (observing && method.getName().equals("prepareStatement")) {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
              ConnectionHolder holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(this);
              assertThat(holder).isNotNull(); assertThat(holder.getConnection()).isSameAs(proxy);
              if (connection == null) connection = (Connection) proxy;
              assertThat(proxy).isSameAs(connection);
              statements++;
            }
            try { return method.invoke(actual, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
          });
    }
  }

  @Test void allThreeSpringProxyEntrancesUseOneReadOnlyConnectionAndDoNotChangeState() {
    var raw = new DriverManagerDataSource("jdbc:h2:mem:readService" + UUID.randomUUID()
        + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    var dataSource = new ObservedDataSource(raw);
    var jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("CREATE TABLE export_jobs (id BIGINT PRIMARY KEY,tenant_id BIGINT,requested_by VARCHAR(100),status VARCHAR(30),approval_state VARCHAR(30),created_at TIMESTAMP,approval_decided_at TIMESTAMP,approval_valid_until TIMESTAMP)");
    jdbc.execute("CREATE TABLE scheduled_jobs (id BIGINT PRIMARY KEY,tenant_id BIGINT,task_type VARCHAR(30))");
    jdbc.execute("CREATE TABLE scheduled_job_runs (id BIGINT PRIMARY KEY,tenant_id BIGINT,job_id BIGINT,status VARCHAR(30),related_entity_type VARCHAR(30),related_entity_id BIGINT)");
    jdbc.execute("CREATE TABLE audit_logs(id BIGINT PRIMARY KEY)");
    jdbc.update("INSERT INTO export_jobs VALUES(5,41,'alice','PENDING_APPROVAL','PENDING',TIMESTAMP '2025-01-02 03:04:05',NULL,NULL)");
    jdbc.update("INSERT INTO scheduled_jobs VALUES(8,41,'EXPORT')");
    jdbc.update("INSERT INTO scheduled_job_runs VALUES(11,41,8,'UNKNOWN','EXPORT',5)");
    jdbc.update("INSERT INTO audit_logs VALUES(1)");
    List<Object> before = snapshot(jdbc);
    AuthorizationService authorization = mock(AuthorizationService.class);
    when(authorization.has(any(), anyString())).thenReturn(true);
    var store = new LegacyExportApprovalReadStore(jdbc, false);
    var auth = new UsernamePasswordAuthenticationToken("alice", null, List.of()); auth.setDetails(41L);
    TenantContext.set(41L);
    try (var context = new AnnotationConfigApplicationContext()) {
      context.register(TxConfig.class);
      context.registerBean("transactionManager", DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
      context.registerBean(LegacyExportApprovalReadService.class,
          () -> new LegacyExportApprovalReadService(store, authorization, Clock.fixed(Instant.parse("2026-02-03T04:05:06Z"), ZoneOffset.UTC)));
      context.refresh();
      var service = context.getBean(LegacyExportApprovalReadService.class);
      assertThat(AopUtils.isAopProxy(service)).isTrue();
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      dataSource.beginObservation();
      assertThat(service.pending(auth, Request.empty()).items()).hasSize(1);
      dataSource.endObservation();
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      dataSource.beginObservation();
      assertThat(service.detail(auth, "5", Request.empty()).schedule().runId()).isEqualTo(11L);
      dataSource.endObservation();
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      dataSource.beginObservation();
      assertThat(service.schedule(auth, "8", "11", Request.empty()).manualReviewRequired()).isTrue();
      dataSource.endObservation();
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      assertThat(snapshot(jdbc)).isEqualTo(before);
    } finally { TenantContext.clear(); }
  }

  private static List<Object> snapshot(JdbcTemplate jdbc) {
    return List.of(jdbc.queryForObject("SELECT COUNT(*) FROM export_jobs", Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_jobs", Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_job_runs", Integer.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs", Integer.class),
        jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=5", String.class),
        jdbc.queryForObject("SELECT approval_state FROM export_jobs WHERE id=5", String.class),
        jdbc.queryForObject("SELECT status FROM scheduled_job_runs WHERE id=11", String.class),
        jdbc.queryForObject("SELECT task_type FROM scheduled_jobs WHERE id=8", String.class));
  }
}
