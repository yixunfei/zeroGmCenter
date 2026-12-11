package com.gmweb.identity.store;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.hibernate.Session;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal identity assignment. The existing JPA transaction owns commit and rollback. */
@Component
public class BusinessUserIdentityStore {
  public enum Result { ASSIGNED, ALREADY_ASSIGNED, NOT_FOUND_OR_TENANT_MISMATCH }

  private final EntityManager entityManager;

  public BusinessUserIdentityStore(EntityManager entityManager) {
    this.entityManager = entityManager;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Result assignFirst(long tenantId, long userId) {
    try {
      if (tenantId <= 0 || userId <= 0 || !TransactionSynchronizationManager.isActualTransactionActive()
          || TransactionSynchronizationManager.isCurrentTransactionReadOnly() || !entityManager.isJoinedToTransaction()) {
        throw failed();
      }
      Session session = entityManager.unwrap(Session.class);
      return session.doReturningWork(connection -> assign(session, connection, tenantId, userId));
    } catch (RuntimeException | LinkageError failure) {
      // JDBC diagnostics can contain generated values. Let the transaction interceptor mark rollback-only.
      throw failed();
    }
  }

  private static Result assign(Session session, Connection connection, long tenantId, long userId) {
    try {
      if (connection.getAutoCommit() || connection.isReadOnly()) throw failed();
      return switch (connection.getMetaData().getDatabaseProductName()) {
        case "MySQL" -> {
          session.flush();
          yield mysqlAssign(connection, tenantId, userId);
        }
        case "H2" -> {
          IdentityStoreDialect dialect = h2Dialect();
          dialect.preflight(connection);
          session.flush();
          yield dialect.assignFirst(connection, tenantId, userId);
        }
        default -> throw failed();
      };
    } catch (SQLException failure) {
      // Do not pass raw SQLExceptions into Hibernate's exception converter and logger.
      throw failed();
    }
  }

  private static IdentityStoreDialect h2Dialect() {
    // Resolve the embedded implementation only after selecting H2 on the actual connection.
    try {
      return Class.forName("com.gmweb.identity.store.h2.H2IdentityDialect")
          .asSubclass(IdentityStoreDialect.class).getConstructor().newInstance();
    } catch (ReflectiveOperationException failure) {
      throw failed();
    }
  }

  private static Result mysqlAssign(Connection connection, long tenantId, long userId) throws SQLException {
    // Connector/J need not inspect the routine body or obtain additional metadata privileges.
    try (PreparedStatement call = connection.prepareStatement("CALL gm_identity_assign_first(?, ?, @gm_identity_result)")) {
      call.setLong(1, tenantId);
      call.setLong(2, userId);
      call.execute();
    }
    try (PreparedStatement query = connection.prepareStatement("SELECT @gm_identity_result");
         ResultSet rows = query.executeQuery()) {
      if (!rows.next()) throw failed();
      return Result.valueOf(rows.getString(1));
    }
  }

  private static IllegalStateException failed() {
    return new IllegalStateException("Identity storage operation failed");
  }
}
