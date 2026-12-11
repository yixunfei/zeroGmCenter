package com.gmweb.repo;

import com.gmweb.model.ApprovalInstantJdbcType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Native reads and writes for the state transitions of one legacy export artifact.
 *
 * <p>The job row is locked {@code FOR UPDATE} in the caller's transaction, the completion timestamp
 * comes from the same database clock the job update uses, and the token deadline is computed by the
 * database from that clock. The instant mapping reuses {@link ApprovalInstantJdbcType}, the type
 * already validated for legacy approval timestamps, so a non-UTC session zone cannot shift the
 * recorded instant.
 *
 * <p>Both terminal writes are single conditional statements: completion and failure each carry the
 * predicate that makes the database, not a Java read-then-save, the arbiter of who wins.
 *
 * <p>The SQL fragments mirror the accepted {@link ExportJobApprovalSql} dialect forms
 * ({@code CURRENT_TIMESTAMP(6)}, {@code DATE_ADD}/{@code DATEADD}). That owner stays scoped to
 * approval decisions and is not widened to artifact completion.
 */
@Component
public class LegacyExportArtifactSql {
  private final JdbcTemplate jdbc;
  private final ApprovalInstantJdbcType instants = new ApprovalInstantJdbcType();
  private final boolean mysql;
  private final Dialect dialect;

  public LegacyExportArtifactSql(JdbcTemplate jdbc, EntityManagerFactory entityManagerFactory) {
    this.jdbc = jdbc;
    this.dialect =
        entityManagerFactory.unwrap(SessionFactoryImplementor.class).getJdbcServices().getDialect();
    this.mysql = dialect instanceof MySQLDialect;
  }

  /** Current read of the completion candidate; the caller's transaction owns the row lock. */
  public Optional<LockedJob> lockForCompletion(long tenantId, long jobId) {
    String sql =
        "SELECT status,query_key,format,object_key,watermark,download_token,artifact_facts_id"
            + " FROM export_jobs WHERE id=? AND tenant_id=? FOR UPDATE";
    List<LockedJob> rows =
        jdbc.query(
            sql,
            (rs, index) ->
                new LockedJob(
                    rs.getString("status"),
                    rs.getString("query_key"),
                    rs.getString("format"),
                    rs.getString("object_key"),
                    rs.getString("watermark"),
                    rs.getString("download_token"),
                    rs.getObject("artifact_facts_id", Long.class)),
            jobId,
            tenantId);
    return rows.stream().findFirst();
  }

  /** The completion transaction's single time source: one database clock reading. */
  public Instant currentTimestamp() {
    return jdbc.queryForObject(
        "SELECT CURRENT_TIMESTAMP(6) AS db_now", (rs, index) -> instant(rs, "db_now"));
  }

  /**
   * Marks the locked job successful and links its facts. The predicate repeats the completion
   * preconditions so a row that changed under the lock cannot be overwritten.
   */
  public int markSucceeded(
      long tenantId,
      long jobId,
      String objectKey,
      int rowCount,
      String watermark,
      String downloadToken,
      long tokenTtlSeconds,
      long factsId) {
    String sql =
        "UPDATE export_jobs SET status='SUCCEEDED', object_key=?, row_count=?, watermark=?,"
            + " download_token=?, token_expires_at="
            + plusSeconds(clock())
            + ", artifact_facts_id=?, updated_at="
            + clock()
            + " WHERE id=? AND tenant_id=? AND status='RUNNING' AND object_key IS NULL"
            + " AND download_token IS NULL AND artifact_facts_id IS NULL";
    return jdbc.update(
        sql,
        objectKey,
        rowCount,
        watermark,
        downloadToken,
        tokenTtlSeconds,
        factsId,
        jobId,
        tenantId);
  }

  /**
   * Fails one claimed job, but only while the database still sees it RUNNING with no completed
   * artifact binding.
   *
   * <p>The predicate is the whole guard: a committed completion, an expired or rejected row, a
   * different tenant or an already bound artifact never matches. A late failure observation
   * therefore cannot rewrite a terminal row, its object key, token, row count or facts link, and
   * no Java read-then-save window is left open.
   */
  public int markFailed(long tenantId, long jobId, String reason) {
    String sql =
        "UPDATE export_jobs SET status='FAILED', failure_reason=?, updated_at="
            + clock()
            + " WHERE id=? AND tenant_id=? AND status='RUNNING'"
            + " AND object_key IS NULL AND download_token IS NULL AND artifact_facts_id IS NULL";
    return jdbc.update(sql, failureReason(reason), jobId, tenantId);
  }

  private static String failureReason(String reason) {
    if (reason == null) return "export failed";
    return reason.substring(0, Math.min(1000, reason.length()));
  }

  private Instant instant(ResultSet rs, String column) throws SQLException {
    return instants.read(rs, column, dialect);
  }

  private String clock() {
    return "CURRENT_TIMESTAMP(6)";
  }

  private String plusSeconds(String operand) {
    return mysql
        ? "DATE_ADD(" + operand + ", INTERVAL ? SECOND)"
        : "DATEADD('SECOND', ?, " + operand + ")";
  }

  /** Completion preconditions read under the row lock. */
  public record LockedJob(
      String status,
      String queryKey,
      String format,
      String objectKey,
      String watermark,
      String downloadToken,
      Long artifactFactsId) {}
}
