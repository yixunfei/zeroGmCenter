package com.gmweb.repo;

import com.gmweb.model.ApprovalInstantJdbcType;
import com.gmweb.service.LegacyExportApprovalValidityConfig;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** SQL and database-clock dialect for legacy export approvals and lazy expiry. */
@Component
public class ExportJobApprovalSql {
  private final JdbcTemplate jdbc;
  private final LegacyExportApprovalValidityConfig validity;
  private final ApprovalInstantJdbcType approvalInstants = new ApprovalInstantJdbcType();
  private final boolean mysql;
  private final EntityManagerFactory entityManagerFactory;

  public ExportJobApprovalSql(JdbcTemplate jdbc, EntityManagerFactory entityManagerFactory,
      LegacyExportApprovalValidityConfig validity) {
    this.jdbc = jdbc;
    this.entityManagerFactory = entityManagerFactory;
    this.mysql = entityManagerFactory.unwrap(SessionFactoryImplementor.class)
        .getJdbcServices().getDialect() instanceof org.hibernate.dialect.MySQLDialect;
    this.validity = validity;
  }

  /** The row predicate is the sole first-decision gate; both verdicts share the DB clock. */
  public int decide(long tenant, long id, String actor, boolean approve) {
    Long ttl = validity.seconds();
    String sql = "UPDATE export_jobs SET status=?, approval_state=?, approved_by=?,"
        + " approval_decided_at=" + clock() + ","
        + " approval_valid_until=" + (ttl == null ? "NULL" : plusSeconds(clock()))
        + ", updated_at=" + clock()
        + " WHERE id=? AND tenant_id=? AND status='PENDING_APPROVAL'"
        + " AND approval_state='PENDING' AND (requested_by IS NULL OR requested_by<>?)";
    return updateAfterZoneCheck(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, approve ? "PENDING" : "REJECTED");
        statement.setString(2, approve ? "APPROVED" : "REJECTED");
        statement.setString(3, actor);
        int index = 4;
        if (ttl != null) statement.setLong(index++, ttl);
        statement.setLong(index++, id);
        statement.setLong(index++, tenant);
        statement.setString(index, actor);
        return statement.executeUpdate();
      }
    });
  }

  public int claim(long tenant, long id) {
    String sql = "UPDATE export_jobs SET status='RUNNING', updated_at=" + clock()
        + " WHERE id=? AND tenant_id=? AND status IN ('PENDING','FAILED') AND "
        + claimablePredicate("approval_valid_until");
    return updateAfterZoneCheck(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setLong(1, id);
        statement.setLong(2, tenant);
        return statement.executeUpdate();
      }
    });
  }

  private int updateAfterZoneCheck(ConnectionCallback<Integer> action) {
    return jdbc.execute((ConnectionCallback<Integer>) connection -> {
      if (mysql) approvalInstants.requireSupportedSession(connection);
      return action.doInConnection(connection);
    });
  }

  public int expireExpired(long tenant, long id) {
    return jdbc.update(
        "UPDATE export_jobs SET status='REJECTED', approval_state='EXPIRED',"
            + " approval_expired_at=" + clock() + ", updated_at=" + clock()
            + " WHERE id=? AND tenant_id=? AND status IN ('PENDING','FAILED')"
            + " AND approval_state='APPROVED' AND approval_valid_until IS NOT NULL AND "
            + expiryDuePredicate("approval_valid_until"),
        id, tenant);
  }

  /** These comparison fragments are also used by the same-statement boundary probes. */
  public String claimablePredicate(String column) {
    return "(" + column + " IS NULL OR " + column + ">" + clock() + ")";
  }

  public String expiryDuePredicate(String column) {
    return "(" + column + "<=" + clock() + ")";
  }

  public String lockExpiryCandidateSql() {
    return "SELECT status,approval_state,query_key,approval_decided_at,approval_valid_until,"
        + " CASE WHEN approval_valid_until IS NOT NULL AND "
        + expiryDuePredicate("approval_valid_until") + " THEN 1 ELSE 0 END AS approval_due"
        + " FROM export_jobs WHERE id=? AND tenant_id=? FOR UPDATE";
  }

  public String lockedProjectionSql() {
    return "SELECT * FROM export_jobs WHERE id=? AND tenant_id=? FOR UPDATE";
  }

  /** Decode the wall-clock value with the same physical connection's actual session zone. */
  public Instant approvalInstant(ResultSet rs, String column) throws SQLException {
    return approvalInstants.read(rs, column, entityManagerFactory.unwrap(SessionFactoryImplementor.class)
        .getJdbcServices().getDialect());
  }

  private String clock() {
    // MySQL TIMESTAMP values are interpreted in the reading/writing session zone.
    // A session-local clock is the matching absolute instant; UTC_TIMESTAMP is not.
    return "CURRENT_TIMESTAMP(6)";
  }

  private String plusSeconds(String operand) {
    return mysql
        ? "DATE_ADD(" + operand + ", INTERVAL ? SECOND)"
        : "DATEADD('SECOND', ?, " + operand + ")";
  }
}
