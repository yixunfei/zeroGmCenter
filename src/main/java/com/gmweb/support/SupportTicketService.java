package com.gmweb.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.service.AuditService;
import com.gmweb.web.OperationConflictException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SupportTicketService {
  private final SupportTicketStore store;
  private final SupportTicketAccess access;
  private final AuditService audit;
  private final ObjectMapper json;

  public SupportTicketService(SupportTicketStore store, SupportTicketAccess access, AuditService audit, ObjectMapper json) {
    this.store = store;
    this.access = access;
    this.audit = audit;
    this.json = json;
  }

  public record Summary(String id, String title, String status, String version, String createdBy, Instant createdAt, Instant updatedAt) {}
  public record Detail(Summary ticket, String description, List<SupportTicketAccess.Link> links) {}
  public record Listing(List<Summary> items, String nextAfter) {}
  public record Entry(String id, String actor, String body, String fromStatus, String toStatus, Instant createdAt) {}
  public record Entries(List<Entry> items, String nextAfter) {}
  public record Changed(Summary ticket, Entry entry) {}

  @Transactional(readOnly = true)
  public Listing list(String state, String after, int size) {
    var actor = access.actor(false, false);
    if (!state.isEmpty()) SupportTicketRequests.state(state);
    limit(size);
    var rows = store.list(actor.tenant(), state, SupportTicketRequests.version(after), size + 1);
    return new Listing(rows.stream().limit(size).map(SupportTicketService::summary).toList(),
        rows.size() > size ? Long.toString(rows.get(size - 1).id()) : null);
  }

  @Transactional(readOnly = true)
  public Detail detail(String id) {
    var actor = access.actor(false, false);
    return detail(ticket(actor.tenant(), SupportTicketRequests.id(id), false));
  }

  @Transactional
  public Detail create(SupportTicketRequests.Create form, String key) {
    SupportTicketRequests.key(key);
    // This short row lock serializes one creator's idempotency lookup across JVMs.
    var actor = access.actor(true, true);
    var associations = access.associations(actor, form);
    String hash = hash(form);
    long id;
    try {
      // Insert first: an absent locking read creates an InnoDB gap shared by unrelated creators.
      id = store.create(actor.tenant(), actor.id(), actor.name(), key, hash, associations.player(), associations.order(),
          associations.command(), form.title(), form.description(), Instant.now());
    } catch (DuplicateKeyException duplicate) {
      var existing = store.existing(actor.tenant(), actor.id(), key);
      if (existing == null) throw duplicate;
      same(existing.hash(), hash);
      return detail(existing);
    }
    audit.record(actor.name(), "SUPPORT_TICKET_CREATED", Long.toString(id), "version=0");
    return detail(ticket(actor.tenant(), id, false));
  }

  @Transactional(readOnly = true)
  public Entries entries(String id, String after, int size) {
    var actor = access.actor(false, false);
    long ticket = SupportTicketRequests.id(id);
    ticket(actor.tenant(), ticket, false);
    limit(size);
    var rows = store.entries(actor.tenant(), ticket, SupportTicketRequests.version(after), size + 1);
    return new Entries(rows.stream().limit(size).map(SupportTicketService::entry).toList(),
        rows.size() > size ? Long.toString(rows.get(size - 1).id()) : null);
  }

  @Transactional
  public Changed change(String id, SupportTicketRequests.Change form, String key) {
    SupportTicketRequests.key(key);
    var actor = access.actor(true, false);
    var ticket = ticket(actor.tenant(), SupportTicketRequests.id(id), true);
    String hash = hash(form);
    Instant now = Instant.now();
    try {
      store.insertEntry(ticket, actor.id(), actor.name(), key, hash, form.body(), form.status(), now);
    } catch (DuplicateKeyException duplicate) {
      var existing = store.existingEntry(actor.tenant(), ticket.id(), actor.id(), key);
      if (existing == null) throw duplicate;
      same(existing.hash(), hash);
      return new Changed(summary(ticket), entry(existing));
    }
    if (ticket.version() != SupportTicketRequests.version(form.expectedVersion()) || ticket.version() == Long.MAX_VALUE)
      throw new OperationConflictException("工单已更新，请重新读取；输入内容已保留");
    if (form.status() != null && form.status().equals(ticket.status()))
      throw new IllegalArgumentException("工单已经处于该状态");
    // A new entry is still uncommitted; stale versions/invalid state or audit failure roll it back.
    store.advance(ticket, form.status(), now);
    audit.record(actor.name(), form.status() == null ? "SUPPORT_TICKET_NOTED" : "SUPPORT_TICKET_STATUS_CHANGED", id,
        "version=" + (ticket.version() + 1) + (form.status() == null ? "" : ";status=" + form.status()));
    return new Changed(summary(ticket(actor.tenant(), ticket.id(), false)),
        entry(store.existingEntry(actor.tenant(), ticket.id(), actor.id(), key)));
  }

  private Detail detail(SupportTicketStore.Ticket row) { return new Detail(summary(row), row.description(), access.links(row)); }
  private SupportTicketStore.Ticket ticket(long tenant, long id, boolean lock) {
    var row = store.ticket(tenant, id, lock);
    if (row == null) throw new IllegalArgumentException("工单不存在");
    return row;
  }
  static Summary summary(SupportTicketStore.Ticket row) {
    return new Summary(Long.toString(row.id()), row.title(), row.status(), Long.toString(row.version()), row.actor(), row.created(), row.updated());
  }
  private static Entry entry(SupportTicketStore.Entry row) {
    return new Entry(Long.toString(row.id()), row.actor(), row.body(), row.from(), row.to(), row.created());
  }
  private static void limit(int size) { if (size < 1 || size > 100) throw new IllegalArgumentException("工单页大小无效"); }
  private static void same(String saved, String current) { if (!saved.equals(current)) throw new OperationConflictException("请求键已用于其他工单内容"); }
  private String hash(Object value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value))); }
    catch (JsonProcessingException | NoSuchAlgorithmException failure) { throw new IllegalStateException("工单请求校验失败"); }
  }
}
