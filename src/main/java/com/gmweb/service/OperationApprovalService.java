package com.gmweb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.OperationApproval;
import com.gmweb.repo.OperationApprovalRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;
import com.gmweb.security.TenantContext;

@Service
public class OperationApprovalService {
  private final OperationApprovalRepository approvals;
  private final ObjectMapper mapper;
  private final OperationsService operations;
  private final OperationTaskService tasks;
  private final AuditService audit;

  public OperationApprovalService(OperationApprovalRepository approvals, ObjectMapper mapper, OperationsService operations,
                                  OperationTaskService tasks, AuditService audit) {
    this.approvals = approvals; this.mapper = mapper; this.operations = operations; this.tasks = tasks; this.audit = audit;
  }

  @Transactional
  public OperationApproval submit(Map<String,Object> body, String key, String submitter, String role) {
    requireRole(role, "OPERATOR", "ADMIN");
    if (key == null || key.isBlank()) throw new IllegalArgumentException("Idempotency-Key is required");
    Long tenant=TenantContext.get() == null ? 1L : TenantContext.require();
    Optional<OperationApproval> prior = approvals.findByTenantIdAndIdempotencyKey(tenant, key);
    if (prior.isPresent()) return prior.get();
    if (body == null) throw new IllegalArgumentException("operationKind and payload are required");
    String kind = String.valueOf(body.getOrDefault("operationKind", body.getOrDefault("kind", "")));
    if (kind.isBlank()) throw new IllegalArgumentException("operationKind is required");
    Object raw = body.get("payload");
    Map<String,Object> payload;
    if (raw instanceof Map<?,?>) payload = mapper.convertValue(raw, new TypeReference<Map<String,Object>>(){});
    else { payload = new LinkedHashMap<>(body); payload.remove("operationKind"); payload.remove("kind"); }
    if (!(kind.equals("mails") || kind.equals("data-mutations"))) throw new IllegalArgumentException("Only mails and data-mutations require approval");
    OperationPreview preview = operations.preview(kind, payload);
    if (!preview.valid()) throw new IllegalArgumentException(String.join("; ", preview.errors()));
    OperationApproval a = new OperationApproval(); a.setTenantId(tenant); a.setOperationKind(kind); a.setRequestPayload(write(payload));
    a.setIdempotencyKey(key); a.setSubmitterName(submitter); a.setTargetCount(preview.targetCount()); a.setStatus("PENDING");
    OperationApproval saved = approvals.save(a);
    audit.record(submitter, "APPROVAL_SUBMITTED", key, "operationKind=" + kind + ",targetCount=" + preview.targetCount());
    return saved;
  }

  public List<OperationApproval> list(String status) { Long tenant=TenantContext.get() == null ? 1L : TenantContext.require(); return status == null || status.isBlank() ? approvals.findByTenantIdOrderByCreatedAtDesc(tenant) : approvals.findByTenantIdAndStatusOrderByCreatedAtDesc(tenant,status); }
  public OperationApproval get(Long id) { return approvals.findByTenantIdAndId(TenantContext.get() == null ? 1L : TenantContext.require(), id).orElseThrow(() -> new IllegalArgumentException("Approval not found")); }

  @Transactional
  public OperationApproval decide(Long id, boolean approve, String actor, String role, String reason) {
    requireRole(role, "ADMIN", "APPROVER");
    OperationApproval a = get(id);
    if (!"PENDING".equals(a.getStatus())) return a;
    if (actor.equals(a.getSubmitterName())) throw new IllegalArgumentException("Submitter cannot approve or reject their own operation");
    a.setApproverName(actor); a.setDecisionReason(safe(reason)); a.setDecidedAt(Instant.now());
    if (!approve) { a.setStatus("REJECTED"); audit.record(actor, "APPROVAL_REJECTED", String.valueOf(id), "decision recorded"); return approvals.save(a); }
    a.setStatus("APPROVED"); approvals.save(a);
    try {
      Map<String,Object> payload = mapper.readValue(a.getRequestPayload(), new TypeReference<Map<String,Object>>(){});
      OperationResult result = tasks.execute(a.getOperationKind(), payload, a.getIdempotencyKey() + ":execution", a.getSubmitterName(),
          () -> "data-mutations".equals(a.getOperationKind()) ? operations.mutate(payload, a.getIdempotencyKey() + ":execution", a.getSubmitterName()) : operations.create(a.getOperationKind(), payload, a.getIdempotencyKey() + ":execution", a.getSubmitterName()));
      a.setOperationId(result.operationId()); a.setResultMessage(result.message()); a.setTargetCount(result.targetCount());
      // Keep the approval decision as the durable state. Execution details are
      // recorded separately so a second decision remains idempotent and does
      // not accidentally execute the operation again.
      a.setExecutedAt(Instant.now());
      audit.record(actor, "APPROVAL_EXECUTED", String.valueOf(id), "operationKind=" + a.getOperationKind());
    } catch (Exception e) { a.setResultMessage("Execution failed"); audit.record(actor, "APPROVAL_EXECUTION_FAILED", String.valueOf(id), "execution failed"); }
    return approvals.save(a);
  }
  private String write(Object x) { try { return mapper.writeValueAsString(x); } catch (Exception e) { throw new IllegalArgumentException("Invalid payload"); } }
  private String safe(String x) { if (x == null) return null; return x.length() > 2000 ? x.substring(0,2000) : x.replaceAll("(?i)(password|token|secret)\\s*[:=]\\s*[^,} ]+", "$1=[REDACTED]"); }
  private void requireRole(String role, String... allowed) { if (role == null || Arrays.stream(allowed).noneMatch(role::equals)) throw new org.springframework.security.access.AccessDeniedException("Insufficient role"); }
}
