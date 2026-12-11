package com.gmweb.repo;

import com.gmweb.model.ExportJob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Native conditional writes and locked current-read projection for legacy approval. */
@Repository
public class ExportJobApprovalStore {
  private final JdbcTemplate jdbc;
  private final ExportJobApprovalSql sql;

  public ExportJobApprovalStore(JdbcTemplate jdbc, ExportJobApprovalSql sql) {
    this.jdbc = jdbc;
    this.sql = sql;
  }

  public int decide(long tenant, long id, String actor, boolean approve) {
    return sql.decide(tenant, id, actor, approve);
  }

  /** Database-clock claim; the repository's compatibility method delegates to this owner. */
  public int claim(long tenant, long id) {
    return sql.claim(tenant, id);
  }

  public int expireExpired(long tenant, long id) {
    return sql.expireExpired(tenant, id);
  }

  /** Current read with the DB-computed due projection; never a detached RR snapshot. */
  public Optional<ExpiryCandidate> lockExpiryCandidate(long tenant, long id) {
    return jdbc.query(sql.lockExpiryCandidateSql(), (rs, ignored) -> new ExpiryCandidate(
        rs.getString("status"), rs.getString("approval_state"), rs.getString("query_key"),
        sql.approvalInstant(rs, "approval_decided_at"), sql.approvalInstant(rs, "approval_valid_until"),
        rs.getInt("approval_due") == 1), id, tenant).stream().findFirst();
  }

  /** Read after CAS in the caller's transaction; this must never reuse a stale JPA entity. */
  public Optional<ExportJob> locked(long tenant, long id) {
    List<ExportJob> rows = jdbc.query(sql.lockedProjectionSql(), this::row, id, tenant);
    return rows.stream().findFirst();
  }

  /** Fresh post-claim read, independent of any caller's JPA persistence context. */
  public Optional<ExportJob> current(long tenant, long id) {
    return jdbc.query("SELECT * FROM export_jobs WHERE id=? AND tenant_id=?", this::row, id, tenant)
        .stream().findFirst();
  }

  private ExportJob row(ResultSet rs, int index) throws SQLException {
    ExportJob job = new ExportJob();
    job.setId(rs.getLong("id"));
    job.setTenantId(rs.getLong("tenant_id"));
    job.setQueryKey(rs.getString("query_key"));
    job.setQueryJson(rs.getString("query_json"));
    job.setFormat(rs.getString("format"));
    job.setStatus(rs.getString("status"));
    job.setRequestedBy(rs.getString("requested_by"));
    job.setApprovedBy(rs.getString("approved_by"));
    job.setApprovalState(rs.getString("approval_state"));
    job.setApprovalDecidedAt(sql.approvalInstant(rs, "approval_decided_at"));
    job.setApprovalValidUntil(sql.approvalInstant(rs, "approval_valid_until"));
    job.setApprovalExpiredAt(sql.approvalInstant(rs, "approval_expired_at"));
    job.setRowCount(rs.getInt("row_count"));
    job.setObjectKey(rs.getString("object_key"));
    job.setWatermark(rs.getString("watermark"));
    job.setDownloadToken(rs.getString("download_token"));
    job.setTokenExpiresAt(instant(rs, "token_expires_at"));
    job.setDownloadCount(rs.getInt("download_count"));
    job.setFailureReason(rs.getString("failure_reason"));
    job.setRequestKey(rs.getString("request_key"));
    job.setRequestHash(rs.getString("request_hash"));
    job.setArtifactFactsId(rs.getObject("artifact_facts_id", Long.class));
    job.setCreatedAt(instant(rs, "created_at"));
    job.setUpdatedAt(instant(rs, "updated_at"));
    return job;
  }

  public record ExpiryCandidate(
      String status,
      String approvalState,
      String queryKey,
      Instant decidedAt,
      Instant validUntil,
      boolean due) {}

  /**
   * Decode the instants using the same physical-session rule as the entity, including created_at.
   */
  private Instant instant(ResultSet rs, String column) throws SQLException {
    return sql.approvalInstant(rs, column);
  }
}
