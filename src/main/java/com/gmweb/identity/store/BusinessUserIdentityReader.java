package com.gmweb.identity.store;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hibernate.CacheMode;
import org.hibernate.Session;
import org.hibernate.dialect.H2Dialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal consistent-read adapter. The caller owns the connection and the transaction. */
@Component
public class BusinessUserIdentityReader {
  public enum Dialect { H2, MYSQL }

  private static final Pattern V4 = Pattern.compile(
      "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
  private static final String MYSQL_TABLES = "SELECT COUNT(*) FROM information_schema.tables "
      + "WHERE table_schema=DATABASE() AND UPPER(engine)='INNODB' AND table_name IN "
      + "('users','tenants','tenant_members','member_role_assignments','roles','role_permissions',"
      + "'permissions','resource_scopes','business_user_incarnation_registry',"
      + "'scheduled_jobs','scheduled_job_runs','export_jobs')";
  private static final String H2_IDENTITY = "SELECT u.id,u.tenant_id,b.user_id,b.tenant_id,b.incarnation,"
      + "r.incarnation,r.tenant_id FROM users u LEFT JOIN business_user_identity b "
      + "ON b.user_id=u.id AND b.tenant_id=u.tenant_id LEFT JOIN business_user_incarnation_registry r "
      + "ON r.incarnation=b.incarnation AND r.tenant_id=u.tenant_id WHERE u.tenant_id=? AND u.id=?";
  private static final String MYSQL_IDENTITY = "SELECT u.id,u.tenant_id,u.id,u.tenant_id,u.business_incarnation,"
      + "r.incarnation,r.tenant_id FROM users u LEFT JOIN business_user_incarnation_registry r "
      + "ON r.incarnation=u.business_incarnation AND r.tenant_id=u.tenant_id WHERE u.tenant_id=? AND u.id=?";

  private final EntityManager entityManager;
  private final DataSource dataSource;

  public BusinessUserIdentityReader(EntityManager entityManager, DataSource dataSource) {
    this.entityManager = entityManager; this.dataSource = dataSource;
  }

  /** Uses configured Hibernate metadata only; the actual connection is checked inside the transaction. */
  public Dialect configuredDialect() {
    try {
      var factory = entityManager.getEntityManagerFactory().unwrap(SessionFactoryImplementor.class);
      var dialect = factory.getJdbcServices().getDialect();
      if (dialect instanceof H2Dialect) return Dialect.H2;
      if (dialect instanceof MySQLDialect) return Dialect.MYSQL;
      throw failed();
    } catch (RuntimeException | LinkageError failure) { throw failed(); }
  }

  /** Must run before the first business read in the newly started owner transaction. */
  public void verifySnapshot(Dialect expected) {
    try {
      Session session = activeSession();
      session.setCacheMode(CacheMode.IGNORE);
      session.doWork(connection -> checkConnection(connection, expected));
    } catch (RuntimeException | LinkageError failure) { throw failed(); }
  }

  /** A candidate route needs transactional engines even for permission and anchor reads. */
  public void verifyTables(Dialect expected) {
    try {
      activeSession().doWork(connection -> {
        checkConnection(connection, expected);
        if (expected == Dialect.MYSQL) {
          try (PreparedStatement statement = connection.prepareStatement(MYSQL_TABLES);
               ResultSet rows = statement.executeQuery()) {
            if (!rows.next() || rows.getInt(1) != 12 || rows.next()) throw failed();
          } catch (SQLException failure) { throw failed(); }
        }
      });
    } catch (RuntimeException | LinkageError failure) { throw failed(); }
  }

  /** Only call for an eligible user already loaded and authorized in this transaction. */
  public String readEligible(Dialect expected, long tenantId, long userId) {
    try {
      if (tenantId <= 0 || userId <= 0) throw failed();
      return activeSession().doReturningWork(connection -> {
        checkConnection(connection, expected);
        try (PreparedStatement statement = connection.prepareStatement(expected == Dialect.H2 ? H2_IDENTITY : MYSQL_IDENTITY)) {
          statement.setLong(1, tenantId);
          statement.setLong(2, userId);
          try (ResultSet rows = statement.executeQuery()) {
            if (!rows.next() || rows.getLong(1) != userId || rows.getLong(2) != tenantId
                || rows.getLong(3) != userId || rows.getLong(4) != tenantId) throw failed();
            String value = rows.getString(5), registered = rows.getString(6);
            long registryTenant = rows.getLong(7);
            if (rows.wasNull() || registryTenant != tenantId || !valid(value) || !value.equals(registered) || rows.next())
              throw failed();
            return value;
          }
        } catch (SQLException failure) { throw failed(); }
      });
    } catch (RuntimeException | LinkageError failure) { throw failed(); }
  }

  public static boolean valid(String value) { return value != null && V4.matcher(value).matches(); }

  private Session activeSession() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isCurrentTransactionReadOnly() || !entityManager.isJoinedToTransaction())
      throw failed();
    return entityManager.unwrap(Session.class);
  }

  private void checkConnection(Connection connection, Dialect expected) {
    try {
      if (expected == null || connection.getAutoCommit()) throw failed();
      Object resource = TransactionSynchronizationManager.getResource(dataSource);
      if (!(resource instanceof ConnectionHolder holder)) throw failed();
      Connection bound = holder.getConnection();
      if (bound != connection && DataSourceUtils.getTargetConnection(bound) != DataSourceUtils.getTargetConnection(connection))
        throw failed();
      var metadata = connection.getMetaData();
      String product = metadata.getDatabaseProductName();
      int isolation = connection.getTransactionIsolation();
      if (expected == Dialect.H2) {
        if (!"H2".equals(product) || !metadata.getDatabaseProductVersion().startsWith("2.2.224")
            || isolation != Connection.TRANSACTION_SERIALIZABLE) throw failed();
      } else if (!"MySQL".equals(product) || isolation != Connection.TRANSACTION_REPEATABLE_READ) throw failed();
    } catch (SQLException failure) { throw failed(); }
  }

  private static IllegalStateException failed() { return new IllegalStateException("Identity read failed"); }
}
