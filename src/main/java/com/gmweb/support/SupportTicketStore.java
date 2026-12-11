package com.gmweb.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class SupportTicketStore {
  private final JdbcTemplate jdbc;
  public SupportTicketStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  record Ticket(long id, long tenant, long creator, String actor, String hash, long player, Long order, Long command,
      String title, String description, String status, long version, Instant created, Instant updated) {}
  record Entry(long id, String actor, String hash, String body, String from, String to, Instant created) {}

  Ticket ticket(long tenant, long id, boolean lock) {
    return jdbc.query("SELECT * FROM support_tickets WHERE tenant_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
        (rs, row) -> ticket(rs), tenant, id).stream().findFirst().orElse(null);
  }

  Ticket existing(long tenant, long creator, String key) {
    // Authorization can establish an earlier InnoDB RR snapshot before the creator lock.
    return jdbc.query("SELECT * FROM support_tickets WHERE tenant_id=? AND created_by_id=? AND request_key=? FOR UPDATE",
        (rs, row) -> ticket(rs), tenant, creator, key).stream().findFirst().orElse(null);
  }

  List<Ticket> list(long tenant, String state, long before, int size) {
    return jdbc.query("""
        SELECT * FROM support_tickets WHERE tenant_id=? AND (?='' OR status=?) AND (?=0 OR id<?)
        ORDER BY id DESC LIMIT ?
        """, (rs, row) -> ticket(rs), tenant, state, state, before, before, size);
  }

  long create(long tenant, long actorId, String actor, String key, String hash, long player, Long order, Long command,
      String title, String description, Instant now) {
    var holder = new GeneratedKeyHolder();
    jdbc.update(connection -> {
      var statement = connection.prepareStatement("""
          INSERT INTO support_tickets(tenant_id,created_by_id,created_by,request_key,request_hash,player_id,order_id,
          command_task_id,title,description,status,version,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,'OPEN',0,?,?)
          """, Statement.RETURN_GENERATED_KEYS);
      Object[] values = {tenant, actorId, actor, key, hash, player, order, command, title, description, Timestamp.from(now), Timestamp.from(now)};
      for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
      return statement;
    }, holder);
    return holder.getKey().longValue();
  }

  Entry existingEntry(long tenant, long ticket, long actor, String key) {
    return jdbc.query("SELECT * FROM support_ticket_entries WHERE tenant_id=? AND ticket_id=? AND actor_id=? AND request_key=? FOR UPDATE",
        (rs, row) -> entry(rs), tenant, ticket, actor, key).stream().findFirst().orElse(null);
  }

  List<Entry> entries(long tenant, long ticket, long before, int size) {
    return jdbc.query("""
        SELECT * FROM support_ticket_entries WHERE tenant_id=? AND ticket_id=? AND (?=0 OR id<?)
        ORDER BY id DESC LIMIT ?
        """, (rs, row) -> entry(rs), tenant, ticket, before, before, size);
  }

  void insertEntry(Ticket ticket, long actorId, String actor, String key, String hash, String body, String state, Instant now) {
    jdbc.update("""
        INSERT INTO support_ticket_entries(tenant_id,ticket_id,actor_id,actor,request_key,request_hash,body,from_status,to_status,created_at)
        VALUES(?,?,?,?,?,?,?,?,?,?)
        """, ticket.tenant(), ticket.id(), actorId, actor, key, hash, body,
        state == null ? null : ticket.status(), state, Timestamp.from(now));
  }

  void advance(Ticket ticket, String state, Instant now) {
    if (jdbc.update("UPDATE support_tickets SET status=?,version=version+1,updated_at=? WHERE tenant_id=? AND id=? AND version=?",
        state == null ? ticket.status() : state, Timestamp.from(now), ticket.tenant(), ticket.id(), ticket.version()) != 1)
      throw new IllegalStateException("工单状态提交失败");
  }

  private static Ticket ticket(ResultSet rs) throws SQLException {
    return new Ticket(rs.getLong("id"), rs.getLong("tenant_id"), rs.getLong("created_by_id"), rs.getString("created_by"),
        rs.getString("request_hash"), rs.getLong("player_id"), rs.getObject("order_id", Long.class), rs.getObject("command_task_id", Long.class),
        rs.getString("title"), rs.getString("description"), rs.getString("status"), rs.getLong("version"),
        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
  }

  private static Entry entry(ResultSet rs) throws SQLException {
    return new Entry(rs.getLong("id"), rs.getString("actor"), rs.getString("request_hash"), rs.getString("body"),
        rs.getString("from_status"), rs.getString("to_status"), rs.getTimestamp("created_at").toInstant());
  }
}
