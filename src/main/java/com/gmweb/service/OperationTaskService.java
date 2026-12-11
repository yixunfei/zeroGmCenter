package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.web.OperationConflictException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;
import com.gmweb.security.TenantContext;

@Service
public class OperationTaskService {
  private final OperationTaskRepository tasks;
  private final IdempotencyRecordRepository records;
  private final ObjectMapper mapper;
  private final com.gmweb.notification.NotificationService notifications;

  public OperationTaskService(OperationTaskRepository tasks, IdempotencyRecordRepository records, ObjectMapper mapper) {
    this(tasks, records, mapper, null);
  }
  @org.springframework.beans.factory.annotation.Autowired
  public OperationTaskService(OperationTaskRepository tasks, IdempotencyRecordRepository records, ObjectMapper mapper, com.gmweb.notification.NotificationService notifications) {
    this.tasks=tasks; this.records=records; this.mapper=mapper; this.notifications=notifications;
  }

  @Transactional
  public OperationResult execute(String kind, Map<String,Object> body, String key, String operator, Supplier<OperationResult> action) {
    if (key == null || key.isBlank()) throw new IllegalArgumentException("Idempotency-Key is required");
    String hash = hash(kind, body);
    Long tenant = TenantContext.get() == null ? 1L : TenantContext.require();
    Optional<IdempotencyRecord> prior=records.findByTenantIdAndIdempotencyKey(tenant, key);
    if (prior.isPresent()) {
      IdempotencyRecord r=prior.get();
      if (!r.getOperationKind().equals(kind) || !r.getRequestHash().equals(hash)) throw new OperationConflictException("Idempotency-Key was already used for a different request");
      return new OperationResult(r.getOperationId(), r.getStatus(), key, r.getTargetCount(), r.getResultMessage());
    }
    OperationTask task=new OperationTask(); task.setTenantId(tenant); task.setOperationKind(kind); task.setStatus("RUNNING"); task.setIdempotencyKey(key); task.setOperatorName(operator); task.setRequestPayload(payload(body)); tasks.saveAndFlush(task);
    OperationResult result;
    try { result=action.get(); task.setStatus(normalize(result.status())); }
    catch (RuntimeException e) { task.setStatus("FAILED"); task.setResultMessage(e.getMessage()); tasks.save(task); if (notifications != null) notifications.notify(new com.gmweb.notification.NotificationMessage("TASK_FAILED", "task:"+task.getId(), "Operation failed: "+kind, e.getMessage(), Map.of("operationKind", kind, "taskId", task.getId()))); throw e; }
    task.setOperationId(result.operationId()); task.setTargetCount(result.targetCount()); task.setResultMessage(result.message()); tasks.save(task);
    IdempotencyRecord r=new IdempotencyRecord(); r.setTenantId(tenant); r.setIdempotencyKey(key); r.setOperationKind(kind); r.setRequestHash(hash); r.setOperationId(result.operationId()); r.setStatus(result.status()); r.setTargetCount(result.targetCount()); r.setResultMessage(result.message()); records.save(r);
    return result;
  }
  public Optional<OperationTask> get(Long id){ return tasks.findByTenantIdAndId(TenantContext.get() == null ? 1L : TenantContext.require(), id); }
  public List<OperationTask> list(String status){ Long tenant=TenantContext.get() == null ? 1L : TenantContext.require(); return status==null||status.isBlank()?tasks.findByTenantIdOrderByCreatedAtDesc(tenant):tasks.findByTenantIdAndStatusOrderByCreatedAtDesc(tenant,status); }
  @Transactional public OperationTask retry(Long id, Supplier<OperationResult> action){ OperationTask t=tasks.findByTenantIdAndId(TenantContext.get() == null ? 1L : TenantContext.require(), id).orElseThrow(()->new IllegalArgumentException("Task not found")); if (t.getCommandKey()!=null) throw new IllegalArgumentException("Use the command retry endpoint for command tasks"); if (!Set.of("FAILED","PARTIAL_FAILED").contains(t.getStatus())) throw new IllegalArgumentException("Only failed tasks can be retried"); t.setStatus("RUNNING"); try { OperationResult r=action.get(); t.setStatus(normalize(r.status())); t.setOperationId(r.operationId()); t.setResultMessage(r.message()); t.setTargetCount(r.targetCount()); } catch(RuntimeException e){t.setStatus("FAILED");t.setResultMessage(e.getMessage());} return tasks.save(t); }
  private String normalize(String s){ return Set.of("PENDING","RUNNING","SUCCEEDED","PARTIAL_FAILED","FAILED","CANCELLED").contains(s)?s:("AUDITED".equals(s)?"SUCCEEDED":s); }
  private String payload(Map<String,Object> b){ try{return mapper.writeValueAsString(b==null?Map.of():b);}catch(Exception e){return String.valueOf(b);} }
  private String hash(String kind, Map<String,Object> b){ try { byte[] d=MessageDigest.getInstance("SHA-256").digest((kind+"\n"+payload(b)).getBytes(StandardCharsets.UTF_8)); StringBuilder x=new StringBuilder();for(byte v:d)x.append(String.format("%02x",v));return x.toString(); }catch(Exception e){throw new IllegalStateException(e);} }
}
