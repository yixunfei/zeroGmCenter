package com.gmweb.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.WorkflowInstance;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.AuditService;
import com.gmweb.service.WorkflowService;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SupportTicketWorkflows {
  private final SupportTicketAccess access;
  private final SupportTicketStore tickets;
  private final SupportTicketWorkflowStore links;
  private final WorkflowService workflows;
  private final AuthorizationService authorization;
  private final AuditService audit;
  private final ObjectMapper json;

  public SupportTicketWorkflows(SupportTicketAccess access, SupportTicketStore tickets, SupportTicketWorkflowStore links,
      WorkflowService workflows, AuthorizationService authorization, AuditService audit, ObjectMapper json) {
    this.access = access; this.tickets = tickets; this.links = links; this.workflows = workflows;
    this.authorization = authorization; this.audit = audit; this.json = json;
  }

  public record Workflow(String id, String key, int version, String status) {}
  public record Link(String id, String requestedBy, String reason, Instant createdAt, boolean available, Workflow workflow) {}
  public record Listing(List<Link> items, String nextAfter) {}
  public record Changed(SupportTicketService.Summary ticket, Link link) {}

  @Transactional(readOnly = true)
  public Listing list(String id, String after, int size) {
    var actor = access.actor(false, false);
    var ticket = ticket(actor.tenant(), SupportTicketRequests.id(id), false);
    if (size < 1 || size > 100) throw new IllegalArgumentException("工单页大小无效");
    var rows = links.list(actor.tenant(), ticket.id(), SupportTicketRequests.version(after), size + 1);
    return new Listing(rows.stream().limit(size).map(row -> view(ticket, row)).toList(),
        rows.size() > size ? Long.toString(rows.get(size - 1).id()) : null);
  }

  @Transactional(readOnly = true)
  public List<WorkflowService.ReviewOption> options(String id) {
    var actor = access.actor(true, false);
    requireWorkflow("workflow:read"); requireWorkflow("workflow:execute");
    return workflows.supportReviewOptions(variables(ticket(actor.tenant(), SupportTicketRequests.id(id), false)));
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Changed start(String id, SupportTicketRequests.Review form, String key) {
    SupportTicketRequests.key(key);
    var actor = access.actor(true, false);
    requireWorkflow("workflow:read"); requireWorkflow("workflow:execute");
    var ticket = ticket(actor.tenant(), SupportTicketRequests.id(id), true);
    String hash = hash(form);
    var prior = links.request(actor.tenant(), ticket.id(), actor.id(), key);
    if (prior != null) {
      if (!hash.equals(prior.hash())) throw new OperationConflictException("请求键已用于其他流程申请");
      return new Changed(SupportTicketService.summary(ticket), view(ticket, prior));
    }
    if (ticket.version() != SupportTicketRequests.version(form.expectedVersion()) || ticket.version() == Long.MAX_VALUE)
      throw new OperationConflictException("工单已更新，请重新读取；输入内容已保留");
    if ("RESOLVED".equals(ticket.status())) throw new OperationConflictException("请先按正常流程重新打开工单");
    var latest = links.latest(actor.tenant(), ticket.id());
    if (latest != null && !Set.of("SUCCEEDED", "REJECTED", "EXPIRED").contains(instance(ticket, latest).getStatus()))
      throw new OperationConflictException("工单已有未结束的人工流程");
    String idem = "support-ticket-review:" + ticket.id() + ":" + actor.id() + ":" + digest(key.getBytes(StandardCharsets.UTF_8));
    var instance = workflows.startSupportReview(form.definitionKey(), Integer.parseInt(form.definitionVersion()), id, idem,
        actor.name(), variables(ticket));
    Instant now = Instant.now();
    links.insert(actor.tenant(), ticket.id(), actor.id(), actor.name(), form.reason(), ticket.version(), key, hash,
        instance.getId(), form.definitionKey(), instance.getDefinitionVersion(), now);
    tickets.advance(ticket, null, now);
    var saved = links.request(actor.tenant(), ticket.id(), actor.id(), key);
    audit.record(actor.name(), "SUPPORT_TICKET_WORKFLOW_STARTED", id,
        "link=" + saved.id() + ";version=" + (ticket.version() + 1));
    return new Changed(SupportTicketService.summary(ticket(actor.tenant(), ticket.id(), false)), view(ticket, saved));
  }

  private Link view(SupportTicketStore.Ticket ticket, SupportTicketWorkflowStore.Link link) {
    Workflow result = null;
    if (permitted("workflow:read")) {
      var instance = instance(ticket, link);
      result = new Workflow(Long.toString(instance.getId()), link.definitionKey(), link.definitionVersion(), instance.getStatus());
    }
    return new Link(Long.toString(link.id()), link.actor(), link.reason(), link.created(), result != null, result);
  }

  private WorkflowInstance instance(SupportTicketStore.Ticket ticket, SupportTicketWorkflowStore.Link link) {
    var instance = workflows.get(link.workflow());
    if (!"support-ticket-review".equals(instance.getBusinessType()) || !Long.toString(ticket.id()).equals(instance.getBusinessKey())
        || !"GRAPH".equals(instance.getRuntimeMode()) || instance.getGameId() != null || instance.getEnvironmentId() != null
        || instance.getZoneId() != null || !Integer.valueOf(link.definitionVersion()).equals(instance.getDefinitionVersion()))
      throw new OperationConflictException("工单流程关联需人工核对");
    return instance;
  }

  private SupportTicketStore.Ticket ticket(long tenant, long id, boolean lock) {
    var ticket = tickets.ticket(tenant, id, lock);
    if (ticket == null) throw new IllegalArgumentException("工单不存在");
    return ticket;
  }
  private static Map<String, Object> variables(SupportTicketStore.Ticket ticket) {
    return Map.of("ticketId", Long.toString(ticket.id()), "status", ticket.status(), "hasOrder", ticket.order() != null,
        "hasCommand", ticket.command() != null);
  }
  private boolean permitted(String permission) {
    return authorization.hasTenantPermission(SecurityContextHolder.getContext().getAuthentication(), permission);
  }
  private void requireWorkflow(String permission) { if (!permitted(permission)) throw new AccessDeniedException("Missing tenant workflow permission"); }
  private String hash(Object value) {
    try { return digest(json.writeValueAsBytes(value)); }
    catch (JsonProcessingException failure) { throw new IllegalStateException("流程请求校验失败"); }
  }
  private static String digest(byte[] value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
    catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("流程请求校验失败"); }
  }
}
