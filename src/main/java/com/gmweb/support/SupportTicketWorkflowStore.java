package com.gmweb.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SupportTicketWorkflowStore {
  private final JdbcTemplate jdbc;
  public SupportTicketWorkflowStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  record Link(long id, long ticket, long actorId, String actor, String reason, long ticketVersion,
      String hash, long workflow, String definitionKey, int definitionVersion, Instant created) {}

  Link request(long tenant, long ticket, long actor, String key) {
    return jdbc.query("SELECT * FROM support_ticket_workflows WHERE tenant_id=? AND ticket_id=? AND actor_id=? AND request_key=? FOR UPDATE",
        (rs, row) -> link(rs), tenant, ticket, actor, key).stream().findFirst().orElse(null);
  }

  Link latest(long tenant, long ticket) {
    return jdbc.query("SELECT * FROM support_ticket_workflows WHERE tenant_id=? AND ticket_id=? ORDER BY id DESC LIMIT 1",
        (rs, row) -> link(rs), tenant, ticket).stream().findFirst().orElse(null);
  }

  List<Link> list(long tenant, long ticket, long before, int size) {
    return jdbc.query("SELECT * FROM support_ticket_workflows WHERE tenant_id=? AND ticket_id=? AND (?=0 OR id<?) ORDER BY id DESC LIMIT ?",
        (rs, row) -> link(rs), tenant, ticket, before, before, size);
  }

  void insert(long tenant, long ticket, long actorId, String actor, String reason, long ticketVersion, String key,
      String hash, long workflow, String definitionKey, int definitionVersion, Instant now) {
    jdbc.update("""
        INSERT INTO support_ticket_workflows(tenant_id,ticket_id,actor_id,actor,reason,ticket_version,request_key,
          request_hash,workflow_id,definition_key,definition_version,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
        """, tenant, ticket, actorId, actor, reason, ticketVersion, key, hash, workflow, definitionKey, definitionVersion, Timestamp.from(now));
  }

  private static Link link(ResultSet rs) throws SQLException {
    return new Link(rs.getLong("id"), rs.getLong("ticket_id"), rs.getLong("actor_id"), rs.getString("actor"),
        rs.getString("reason"), rs.getLong("ticket_version"), rs.getString("request_hash"), rs.getLong("workflow_id"),
        rs.getString("definition_key"), rs.getInt("definition_version"), rs.getTimestamp("created_at").toInstant());
  }
}
