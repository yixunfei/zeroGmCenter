package com.gmweb.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SupportEvidenceStore {
  private static final String METADATA = "id,actor,request_hash,caption,filename,bytes_count,sha256,created_at";
  private final JdbcTemplate jdbc;
  public SupportEvidenceStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  record Evidence(long id, String actor, String requestHash, String caption, String filename, int bytes, String sha256, Instant created) {}
  record Usage(long files, long bytes) {}
  record Content(String filename, int bytes, String sha256, byte[] content) {}

  long lockBudget(long tenant) {
    // Duplicate INSERT errors retain shared record locks in InnoDB. The no-op upsert
    // acquires the same exclusive row lock immediately, without an S-to-X upgrade race.
    jdbc.update("INSERT INTO support_evidence_budgets(tenant_id,stored_bytes) VALUES(?,0) ON DUPLICATE KEY UPDATE stored_bytes=stored_bytes", tenant);
    return jdbc.queryForObject("SELECT stored_bytes FROM support_evidence_budgets WHERE tenant_id=? FOR UPDATE", Long.class, tenant);
  }

  void consume(long tenant, long previous, int bytes) {
    if (jdbc.update("UPDATE support_evidence_budgets SET stored_bytes=stored_bytes+? WHERE tenant_id=? AND stored_bytes=?",
        bytes, tenant, previous) != 1) throw new IllegalStateException("证据容量提交失败");
  }

  Usage usage(long tenant, long ticket) {
    return jdbc.queryForObject("SELECT COUNT(*) AS files,COALESCE(SUM(bytes_count),0) AS bytes FROM support_ticket_evidence WHERE tenant_id=? AND ticket_id=?",
        (rs, row) -> new Usage(rs.getLong("files"), rs.getLong("bytes")), tenant, ticket);
  }

  Evidence request(long tenant, long ticket, long actor, String key) {
    return jdbc.query("SELECT " + METADATA + " FROM support_ticket_evidence WHERE tenant_id=? AND ticket_id=? AND actor_id=? AND request_key=? FOR UPDATE",
        (rs, row) -> evidence(rs), tenant, ticket, actor, key).stream().findFirst().orElse(null);
  }

  List<Evidence> list(long tenant, long ticket, long before, int size) {
    return jdbc.query("SELECT " + METADATA + " FROM support_ticket_evidence WHERE tenant_id=? AND ticket_id=? AND (?=0 OR id<?) ORDER BY id DESC LIMIT ?",
        (rs, row) -> evidence(rs), tenant, ticket, before, before, size);
  }

  void insert(long tenant, long ticket, long actorId, String actor, String key, String hash, long version, String caption,
      SupportEvidencePolicy.Incoming file, Instant now) {
    jdbc.update(connection -> {
      var statement = connection.prepareStatement("""
          INSERT INTO support_ticket_evidence(tenant_id,ticket_id,actor_id,actor,request_key,request_hash,ticket_version,
            caption,filename,bytes_count,sha256,content,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
          """);
      Object[] values = {tenant, ticket, actorId, actor, key, hash, version, caption, file.filename(), file.content().length,
          file.sha256(), file.content(), Timestamp.from(now)};
      for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
      return statement;
    });
  }

  Optional<Content> content(long tenant, long ticket, long id) {
    return jdbc.query("SELECT filename,bytes_count,sha256,content FROM support_ticket_evidence WHERE tenant_id=? AND ticket_id=? AND id=?",
        (rs, row) -> new Content(rs.getString("filename"), rs.getInt("bytes_count"), rs.getString("sha256"), rs.getBytes("content")),
        tenant, ticket, id).stream().findFirst();
  }

  private static Evidence evidence(ResultSet rs) throws SQLException {
    return new Evidence(rs.getLong("id"), rs.getString("actor"), rs.getString("request_hash"), rs.getString("caption"),
        rs.getString("filename"), rs.getInt("bytes_count"), rs.getString("sha256"), rs.getTimestamp("created_at").toInstant());
  }
}
