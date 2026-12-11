package com.gmweb.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Small, tenant-scoped projection for facts not present in the approval read store. */
@Repository
public class LegacyApprovalObservationStore {
  private final JdbcTemplate jdbc;
  public LegacyApprovalObservationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public record Parent(long id, Long jobId, String status, String type, Long childId,
      boolean cancelRequested, Long foundJobId, String taskType, Long gameId, Long environmentId) {}

  public Optional<Parent> parent(long tenant, long runId) {
    if (tenant <= 0 || runId <= 0) throw new IllegalArgumentException("positive identity required");
    List<Parent> rows = jdbc.query("SELECT r.id,r.job_id,r.status,r.related_entity_type,r.related_entity_id,"
        + "CASE WHEN r.cancel_requested IS NULL THEN 0 ELSE 1 END AS cancel_present,"
        + "j.id AS found_job_id,j.task_type,j.game_id,j.environment_id FROM scheduled_job_runs r "
        + "LEFT JOIN scheduled_jobs j ON j.id=r.job_id AND j.tenant_id=? WHERE r.tenant_id=? AND r.id=?",
        (rs, n) -> new Parent(rs.getLong("id"), number(rs, "job_id"), rs.getString("status"),
            rs.getString("related_entity_type"), number(rs, "related_entity_id"), rs.getInt("cancel_present") != 0,
            number(rs, "found_job_id"), rs.getString("task_type"), number(rs, "game_id"),
            number(rs, "environment_id")), tenant, tenant, runId);
    return rows.stream().findFirst();
  }

  private static Long number(ResultSet rs, String name) throws SQLException {
    long value = rs.getLong(name);
    return rs.wasNull() ? null : value;
  }
}
