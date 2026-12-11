package com.gmweb.service;

import com.gmweb.identity.store.BusinessUserIdentityStore;
import com.gmweb.model.User;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.regex.Pattern;
import org.hibernate.Session;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The legacy insert and first assignment share the caller's Hibernate transaction. */
@Component
public class UserCreationPersistence {
  private static final Pattern H2_USERNAME_INDEX = Pattern.compile(
      "(?i)\\bON\\s+(?:\"?PUBLIC\"?\\.)?\"?USERS\"?\\s*\\(\\s*\"?USERNAME\"?\\s+NULLS (?:FIRST|LAST)\\s*\\)");
  private static final Pattern MYSQL_USERNAME_INDEX = Pattern.compile("(?i) for key '(?:users\\.)?username'$ ".trim());
  private static final String INSERT = "INSERT INTO users "
      + "(username,password,role,enabled,tenant_id,failed_login_attempts,locked_until,permission_version,updated_at) "
      + "VALUES (?,?,?,?,?,?,?,?,?)";
  private final EntityManager em;
  private final BusinessUserIdentityStore identities;

  public UserCreationPersistence(EntityManager em, BusinessUserIdentityStore identities) {
    this.em = em;
    this.identities = identities;
  }

  /** Called before any creation-path reads, including when joining an existing transaction. */
  public void requireOwner() {
    try {
      if (!TransactionSynchronizationManager.isActualTransactionActive()
          || TransactionSynchronizationManager.isCurrentTransactionReadOnly() || !em.isJoinedToTransaction()) {
        throw failed();
      }
      em.unwrap(Session.class).doWork(connection -> {
        try {
          if (connection.getAutoCommit() || connection.isReadOnly()
              || ("H2".equals(connection.getMetaData().getDatabaseProductName())
                  && connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)) {
            throw failed();
          }
        } catch (SQLException failure) {
          throw failed();
        }
      });
    } catch (RuntimeException failure) {
      throw failed();
    }
  }

  public boolean usernameExists(String username) {
    return exists("SELECT 1 FROM users WHERE username=?", username);
  }

  public boolean hasAnyUsers() {
    return exists("SELECT 1 FROM users", null);
  }

  private boolean exists(String sql, String username) {
    try {
      return em.unwrap(Session.class).doReturningWork(connection -> {
        try (var statement = connection.prepareStatement(sql)) {
          if (username != null) statement.setString(1, username);
          statement.setMaxRows(1);
          try (var rows = statement.executeQuery()) { return rows.next(); }
        } catch (SQLException failure) {
          throw failed();
        }
      });
    } catch (RuntimeException failure) {
      throw failed();
    }
  }

  public User insertAndAssign(User candidate) {
    try {
      // Use the actual Hibernate connection so SQL errors can be classified before Hibernate
      // logs database diagnostics. The timestamp matches User's existing @PrePersist behavior.
      LocalDateTime now = LocalDateTime.now();
      long id = em.unwrap(Session.class).doReturningWork(connection -> insert(connection, candidate, now));
      User saved = em.find(User.class, id);
      if (saved == null) throw failed();
      em.flush();
      if (identities.assignFirst(saved.getTenantId(), id) != BusinessUserIdentityStore.Result.ASSIGNED) {
        throw failed();
      }
      return saved;
    } catch (UsernameConflict conflict) {
      throw new IllegalArgumentException("Username already exists");
    } catch (RuntimeException failure) {
      throw failed();
    }
  }

  private static long insert(Connection connection, User user, LocalDateTime now) {
    try (var statement = connection.prepareStatement(INSERT, Statement.RETURN_GENERATED_KEYS)) {
      statement.setString(1, user.getUsername());
      statement.setString(2, user.getPassword());
      statement.setString(3, user.getRole());
      statement.setBoolean(4, user.isEnabled());
      statement.setLong(5, user.getTenantId());
      statement.setInt(6, user.getFailedLoginAttempts());
      statement.setTimestamp(7, user.getLockedUntil() == null ? null : Timestamp.valueOf(user.getLockedUntil()));
      statement.setLong(8, user.getPermissionVersion());
      statement.setTimestamp(9, Timestamp.valueOf(now));
      if (statement.executeUpdate() != 1) throw failed();
      try (var keys = statement.getGeneratedKeys()) {
        if (!keys.next()) throw failed();
        long id = keys.getLong(1);
        if (id <= 0 || keys.next()) throw failed();
        return id;
      }
    } catch (SQLException failure) {
      try {
        if (usernameConflict(connection.getMetaData().getDatabaseProductName(), failure)) {
          throw new UsernameConflict();
        }
      } catch (SQLException ignored) {
        // Connection metadata is unavailable: do not guess that this was a username collision.
      }
      throw failed();
    }
  }

  private static boolean usernameConflict(String product, SQLException failure) {
    String message = failure.getMessage();
    if (message == null) return false;
    return switch (product.toUpperCase(Locale.ROOT)) {
      case "H2" -> failure.getErrorCode() == 23505 && H2_USERNAME_INDEX.matcher(message).find();
      case "MYSQL" -> failure.getErrorCode() == 1062 && MYSQL_USERNAME_INDEX.matcher(message).find();
      default -> false;
    };
  }

  private static IllegalStateException failed() {
    return new IllegalStateException("User creation failed");
  }

  private static final class UsernameConflict extends RuntimeException {}
}
