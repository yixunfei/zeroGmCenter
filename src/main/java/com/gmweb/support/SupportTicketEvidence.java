package com.gmweb.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.service.AuditService;
import com.gmweb.web.OperationConflictException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
public class SupportTicketEvidence {
  private final SupportTicketAccess access;
  private final SupportTicketStore tickets;
  private final SupportEvidenceStore evidence;
  private final SupportEvidencePolicy policy;
  private final AuditService audit;
  private final ObjectMapper json;

  public SupportTicketEvidence(SupportTicketAccess access, SupportTicketStore tickets, SupportEvidenceStore evidence,
      SupportEvidencePolicy policy, AuditService audit, ObjectMapper json) {
    this.access = access; this.tickets = tickets; this.evidence = evidence; this.policy = policy; this.audit = audit; this.json = json;
  }

  public record File(String id, String filename, int bytes, String sha256, String caption, String uploadedBy, Instant createdAt) {}
  public record Listing(List<File> items, String nextAfter, SupportEvidencePolicy.Limits limits) {}
  public record Uploaded(SupportTicketService.Summary ticket, File evidence) {}
  public record Download(String filename, byte[] content, String sha256) {}
  private record Fingerprint(SupportTicketRequests.Evidence form, String filename, int bytes, String sha256) {}

  @Transactional(readOnly = true)
  public Listing list(String id, String after, int size) {
    var actor = access.actor(false, false);
    long ticket = SupportTicketRequests.id(id); ticket(actor.tenant(), ticket, false);
    if (size < 1 || size > 100) throw new IllegalArgumentException("工单页大小无效");
    var rows = evidence.list(actor.tenant(), ticket, SupportTicketRequests.version(after), size + 1);
    return new Listing(rows.stream().limit(size).map(SupportTicketEvidence::view).toList(),
        rows.size() > size ? Long.toString(rows.get(size - 1).id()) : null, policy.limits());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Uploaded upload(String id, SupportTicketRequests.Evidence form, MultipartFile multipart, String key) {
    SupportTicketRequests.key(key);
    var actor = access.actor(true, false);
    long ticketId = SupportTicketRequests.id(id); ticket(actor.tenant(), ticketId, false);
    // Independent budget row first, then ticket. Other ticket writers never wait on this budget.
    long stored = evidence.lockBudget(actor.tenant());
    var ticket = ticket(actor.tenant(), ticketId, true);
    // Multipart has already been resolved to bounded content/spools. Materialize bytes
    // under the tenant mutex so waiting uploads do not retain their own large arrays.
    var file = policy.read(multipart);
    String fingerprint = fingerprint(form, file);
    var prior = evidence.request(actor.tenant(), ticketId, actor.id(), key);
    if (prior != null) {
      if (!fingerprint.equals(prior.requestHash())) throw new OperationConflictException("请求键已用于其他证据内容");
      return new Uploaded(SupportTicketService.summary(ticket), view(prior));
    }
    if (ticket.version() != SupportTicketRequests.version(form.expectedVersion()) || ticket.version() == Long.MAX_VALUE)
      throw new OperationConflictException("工单已更新，请重新读取；文件和输入内容已保留");
    var usage = evidence.usage(actor.tenant(), ticketId);
    policy.requireCapacity(file.content().length, usage.files(), usage.bytes(), stored);
    Instant now = Instant.now();
    evidence.insert(actor.tenant(), ticketId, actor.id(), actor.name(), key, fingerprint, ticket.version(), form.caption(), file, now);
    evidence.consume(actor.tenant(), stored, file.content().length);
    tickets.advance(ticket, null, now);
    var saved = evidence.request(actor.tenant(), ticketId, actor.id(), key);
    audit.record(actor.name(), "SUPPORT_TICKET_EVIDENCE_UPLOADED", id,
        "evidence=" + saved.id() + ";bytes=" + saved.bytes() + ";version=" + (ticket.version() + 1));
    return new Uploaded(SupportTicketService.summary(ticket(actor.tenant(), ticketId, false)), view(saved));
  }

  @Transactional
  public Optional<Download> download(String id, String evidenceId) {
    var actor = access.actor(false, false);
    long ticketId = SupportTicketRequests.id(id); ticket(actor.tenant(), ticketId, false);
    var file = evidence.content(actor.tenant(), ticketId, SupportTicketRequests.id(evidenceId));
    if (file.isEmpty()) return Optional.empty();
    var stored = file.get(); SupportEvidencePolicy.verify(stored.content(), stored.bytes(), stored.sha256());
    audit.record(actor.name(), "SUPPORT_TICKET_EVIDENCE_DOWNLOADED", id, "evidence=" + evidenceId + ";bytes=" + stored.bytes());
    return Optional.of(new Download(stored.filename(), stored.content(), stored.sha256()));
  }

  private SupportTicketStore.Ticket ticket(long tenant, long id, boolean lock) {
    var ticket = tickets.ticket(tenant, id, lock);
    if (ticket == null) throw new IllegalArgumentException("工单不存在");
    return ticket;
  }
  private static File view(SupportEvidenceStore.Evidence file) {
    return new File(Long.toString(file.id()), file.filename(), file.bytes(), file.sha256(), file.caption(), file.actor(), file.created());
  }
  private String fingerprint(SupportTicketRequests.Evidence form, SupportEvidencePolicy.Incoming file) {
    try { return SupportEvidencePolicy.sha256(json.writeValueAsBytes(new Fingerprint(form, file.filename(), file.content().length, file.sha256()))); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("证据请求校验失败"); }
  }
}
