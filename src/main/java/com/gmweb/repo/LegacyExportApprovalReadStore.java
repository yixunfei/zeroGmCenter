package com.gmweb.repo;

import com.gmweb.model.ApprovalInstantJdbcType;
import jakarta.persistence.EntityManagerFactory;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Bounded tenant-scoped facts only. The caller owns the read-only transaction and policy. */
@Repository
public class LegacyExportApprovalReadStore {
  private final JdbcTemplate jdbc;
  private final boolean mysql;
  private static final String EXPORT_COLUMNS = "e.id,e.status,e.approval_state,e.created_at,"
      + "e.approval_decided_at,e.approval_valid_until";
  private static final String RUN_COLUMNS = "SELECT r.id,r.job_id,r.status,r.related_entity_type,"
      + "r.related_entity_id,j.id AS found_job_id,j.task_type FROM scheduled_job_runs r "
      + "LEFT JOIN scheduled_jobs j ON j.id=r.job_id AND j.tenant_id=? WHERE r.tenant_id=? AND ";

  @org.springframework.beans.factory.annotation.Autowired
  public LegacyExportApprovalReadStore(JdbcTemplate jdbc, EntityManagerFactory emf) {
    this(jdbc, emf.unwrap(SessionFactoryImplementor.class).getJdbcServices().getDialect() instanceof MySQLDialect);
  }

  LegacyExportApprovalReadStore(JdbcTemplate jdbc, boolean mysql) {
    this.jdbc = jdbc;
    this.mysql = mysql;
  }

  public record ExportRow(long id, String requestedBy, String status, String approvalState,
      Instant createdAt, Instant approvalDecidedAt, Instant approvalValidUntil) {}
  public record ScheduleChildRow(long id, String status, String approvalState, Instant createdAt,
      Instant approvalDecidedAt, Instant approvalValidUntil) {}
  public record RunRow(long id, Long jobId, String status, String type, Long childId,
      Long foundJobId, String taskType) {}
  /** count=0: absent; count>1: ambiguous; count=1 with null or changed run: changed. */
  public record AssociationRow(long childId, long count, Long anchorId, RunRow run) {}
  private record Raw(long id, String requestedBy, String status, String state, Object created,
      Object decided, Object valid) {}
  private record Group(long child, long count, long anchor) {}

  public List<ExportRow> pendingPage(long tenant, long afterId, int limitPlusOne,
      String requestedBy, Long childId) {
    positive(tenant); if (afterId < 0 || limitPlusOne < 2 || limitPlusOne > 101) throw new IllegalArgumentException("invalid page");
    if (childId != null) positive(childId);
    if (requestedBy != null && (requestedBy.isBlank() || requestedBy.length() > 100
        || !requestedBy.equals(requestedBy.strip()) || requestedBy.codePoints().anyMatch(Character::isISOControl)))
      throw new IllegalArgumentException("invalid requester");
    String q = "SELECT " + EXPORT_COLUMNS + ",e.requested_by FROM export_jobs e WHERE e.tenant_id=?"
        + " AND e.status='PENDING_APPROVAL' AND " + exact("e.status", "PENDING_APPROVAL")
        + " AND e.approval_state='PENDING' AND " + exact("e.approval_state", "PENDING")
        + " AND e.id>?" + (requestedBy == null ? "" : " AND e.requested_by=?")
        + (childId == null ? "" : " AND e.id=?") + " ORDER BY e.id ASC LIMIT ?";
    List<Object> args = new ArrayList<>(List.of(tenant, afterId));
    if (requestedBy != null) args.add(requestedBy);
    if (childId != null) args.add(childId);
    args.add(limitPlusOne);
    return exports(q, args, true);
  }

  public Optional<ExportRow> detail(long tenant, long exportId) {
    positive(tenant); positive(exportId);
    return exports("SELECT " + EXPORT_COLUMNS + ",e.requested_by FROM export_jobs e WHERE e.tenant_id=? AND e.id=?",
        List.of(tenant, exportId), true).stream().findFirst();
  }

  public Optional<ScheduleChildRow> scheduleChild(long tenant, long exportId) {
    positive(tenant); positive(exportId);
    return exports("SELECT " + EXPORT_COLUMNS + " FROM export_jobs e WHERE e.tenant_id=? AND e.id=?",
        List.of(tenant, exportId), false).stream().map(e -> new ScheduleChildRow(e.id(), e.status(),
            e.approvalState(), e.createdAt(), e.approvalDecidedAt(), e.approvalValidUntil())).findFirst();
  }

  public Optional<RunRow> runById(long tenant, long runId) {
    positive(tenant); positive(runId);
    return runs(RUN_COLUMNS + "r.id=?", List.of(tenant, tenant, runId)).stream().findFirst();
  }

  public Optional<RunRow> runByJob(long tenant, long jobId, long runId) {
    positive(tenant); positive(jobId); positive(runId);
    return runs(RUN_COLUMNS + "r.id=? AND r.job_id=?", List.of(tenant, tenant, runId, jobId)).stream().findFirst();
  }

  public List<AssociationRow> associations(long tenant, Collection<Long> childIds) {
    positive(tenant); Objects.requireNonNull(childIds, "childIds");
    LinkedHashSet<Long> ids = new LinkedHashSet<>();
    for (Long id : childIds) { if (id == null) throw new IllegalArgumentException("null id"); positive(id); ids.add(id); }
    if (ids.size() > 100) throw new IllegalArgumentException("too many ids");
    if (ids.isEmpty()) return List.of();
    List<Object> args = new ArrayList<>(); args.add(tenant); args.addAll(ids);
    String sql = "SELECT r.related_entity_id,COUNT(*),MIN(r.id) FROM scheduled_job_runs r"
        + " WHERE r.tenant_id=? AND r.related_entity_type='EXPORT' AND " + exact("r.related_entity_type", "EXPORT")
        + " AND r.related_entity_id IN (" + placeholders(ids.size()) + ") GROUP BY r.related_entity_id";
    List<Group> groups = jdbc.query(sql, (rs, n) -> new Group(rs.getLong(1), rs.getLong(2), rs.getLong(3)), args.toArray());
    Map<Long, Group> byChild = new HashMap<>(); List<Long> anchors = new ArrayList<>();
    for (Group group : groups) { byChild.put(group.child(), group); if (group.count() == 1) anchors.add(group.anchor()); }
    Map<Long, RunRow> byRun = new HashMap<>();
    if (!anchors.isEmpty()) {
      List<Object> runArgs = new ArrayList<>(List.of(tenant, tenant)); runArgs.addAll(anchors);
      for (RunRow row : runs(RUN_COLUMNS + "r.id IN (" + placeholders(anchors.size()) + ")", runArgs)) byRun.put(row.id(), row);
    }
    List<AssociationRow> result = new ArrayList<>();
    for (long id : ids) {
      Group group = byChild.get(id);
      result.add(group == null ? new AssociationRow(id, 0, null, null)
          : new AssociationRow(id, group.count(), group.anchor(), group.count() == 1 ? byRun.get(group.anchor()) : null));
    }
    return List.copyOf(result);
  }

  private List<RunRow> runs(String sql, List<Object> args) {
    return List.copyOf(jdbc.query(sql, (rs, n) -> new RunRow(rs.getLong("id"), nullableLong(rs, "job_id"),
        rs.getString("status"), rs.getString("related_entity_type"), nullableLong(rs, "related_entity_id"),
        nullableLong(rs, "found_job_id"), rs.getString("task_type")), args.toArray()));
  }

  private List<ExportRow> exports(String sql, List<Object> args, boolean requester) {
    return jdbc.execute((ConnectionCallback<List<ExportRow>>) c -> {
      List<Raw> raw = new ArrayList<>();
      try (PreparedStatement ps = c.prepareStatement(sql)) {
        for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            raw.add(new Raw(rs.getLong("id"), requester ? rs.getString("requested_by") : null,
                rs.getString("status"), rs.getString("approval_state"), rawTime(rs, "created_at"),
                rawTime(rs, "approval_decided_at"), rawTime(rs, "approval_valid_until")));
          }
        }
      }
      ZoneId zone = mysql && raw.stream().anyMatch(r -> r.created() != null || r.decided() != null || r.valid() != null)
          ? ApprovalInstantJdbcType.sessionZone(c) : null;
      List<ExportRow> result = new ArrayList<>();
      for (Raw row : raw) result.add(new ExportRow(row.id(), row.requestedBy(), row.status(), row.state(),
          instant(row.created(), zone), instant(row.decided(), zone), instant(row.valid(), zone)));
      return List.copyOf(result);
    });
  }

  private Object rawTime(ResultSet rs, String column) throws SQLException {
    return mysql ? rs.getObject(column, LocalDateTime.class) : rs.getObject(column, OffsetDateTime.class);
  }
  private Instant instant(Object value, ZoneId zone) {
    return value == null ? null : mysql ? ((LocalDateTime) value).atZone(zone).toInstant() : ((OffsetDateTime) value).toInstant();
  }
  private String exact(String column, String literal) {
    return mysql ? "CAST(" + column + " AS BINARY)=CAST('" + literal + "' AS BINARY)"
        : "STRINGTOUTF8(" + column + ")=STRINGTOUTF8('" + literal + "')";
  }
  private static Long nullableLong(ResultSet rs, String name) throws SQLException {
    long value = rs.getLong(name); return rs.wasNull() ? null : value;
  }
  private static String placeholders(int count) { return String.join(",", Collections.nCopies(count, "?")); }
  private static void positive(long id) { if (id <= 0) throw new IllegalArgumentException("id must be positive"); }
}
