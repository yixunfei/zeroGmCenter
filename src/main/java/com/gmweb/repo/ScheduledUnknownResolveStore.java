package com.gmweb.repo;

import com.gmweb.model.ApprovalInstantJdbcType;
import jakarta.persistence.EntityManagerFactory;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The independent resolution owner holds locks in parent, definition, child order. */
@Component
public class ScheduledUnknownResolveStore {
  private final JdbcTemplate jdbc;
  private final Dialect dialect;
  public ScheduledUnknownResolveStore(JdbcTemplate jdbc, EntityManagerFactory emf) {
    this.jdbc = jdbc;
    this.dialect = emf.unwrap(SessionFactoryImplementor.class).getJdbcServices().getDialect();
  }
  public record Parent(long id, long jobId, String status, long token, String type, Long childId, String cancelRequested) {}
  public record Definition(String taskType, Long gameId, Long environmentId) {}
  public record Child(String status, String approvalState, Instant createdAt) {}
  public Parent parent(long tenant, long id, boolean lock) {
    var rows = jdbc.query("SELECT id,job_id,status,fencing_token,related_entity_type,related_entity_id,cancel_requested FROM scheduled_job_runs WHERE tenant_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
        (rs, n) -> new Parent(rs.getLong("id"), rs.getLong("job_id"), rs.getString("status"), rs.getLong("fencing_token"), rs.getString("related_entity_type"), nullable(rs,"related_entity_id"), rs.getString("cancel_requested")), tenant, id);
    return rows.isEmpty() ? null : rows.get(0);
  }
  public Definition definition(long tenant, long id) {
    var rows = jdbc.query("SELECT task_type,game_id,environment_id FROM scheduled_jobs WHERE tenant_id=? AND id=? FOR UPDATE",
        (rs,n) -> new Definition(rs.getString("task_type"),nullable(rs,"game_id"),nullable(rs,"environment_id")),tenant,id);
    return rows.isEmpty() ? null : rows.get(0);
  }
  public Child child(long tenant, long id) {
    var rows = jdbc.query("SELECT status,approval_state,created_at FROM export_jobs WHERE tenant_id=? AND id=? FOR UPDATE",
        (rs,n) -> new Child(rs.getString("status"),rs.getString("approval_state"),new ApprovalInstantJdbcType().read(rs,"created_at",dialect)),tenant,id);
    return rows.isEmpty() ? null : rows.get(0);
  }
  public int resolveExport(long tenant, Parent parent, String outcome, Instant now) {
    String sql="UPDATE scheduled_job_runs SET status=?,error_summary=?,finished_at=? WHERE tenant_id=? AND id=? AND status='UNKNOWN' AND "
        + exact("status","UNKNOWN") + " AND fencing_token=? AND related_entity_type='EXPORT' AND "
        + exact("related_entity_type","EXPORT") + " AND related_entity_id=?";
    return jdbc.update(connection -> {
      var statement=connection.prepareStatement(sql);
      statement.setString(1,outcome);statement.setString(2,"manual resolution: "+outcome);
      // ScheduledJobRun uses Hibernate's TIMESTAMP_UTC Instant mapping.
      statement.setTimestamp(3,Timestamp.from(now),Calendar.getInstance(TimeZone.getTimeZone("UTC")));
      statement.setLong(4,tenant);statement.setLong(5,parent.id());statement.setLong(6,parent.token());statement.setLong(7,parent.childId());
      return statement;
    });
  }
  private String exact(String column, String literal) {
    return dialect instanceof MySQLDialect ? "CAST("+column+" AS BINARY)=CAST('"+literal+"' AS BINARY)"
        : "STRINGTOUTF8("+column+")=STRINGTOUTF8('"+literal+"')";
  }
  private static Long nullable(ResultSet rs,String column) throws SQLException {
    long value=rs.getLong(column); return rs.wasNull()?null:value;
  }
}
