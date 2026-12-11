package com.gmweb.service;

import static com.gmweb.service.ScheduledUnknownResolveException.Reason.*;
import static com.gmweb.service.ScheduledUnknownResolveException.conflict;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.security.core.context.SecurityContextHolder;

@Service
public class ScheduledUnknownResolveService {
  static final class SucceededReceipt extends LegacyApprovalWriteReceipt {
    private SucceededReceipt(long tenant, long job, long run, long child) { super(tenant, job, run, child,
        LegacyApprovalHint.Kind.MANUAL_RESOLVED, LegacyApprovalHint.Outcome.SUCCEEDED); }
  }
  static final class FailedReceipt extends LegacyApprovalWriteReceipt {
    private FailedReceipt(long tenant, long job, long run, long child) { super(tenant, job, run, child,
        LegacyApprovalHint.Kind.MANUAL_RESOLVED, LegacyApprovalHint.Outcome.FAILED); }
  }
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalCommitHooks commitHooks;
  @org.springframework.beans.factory.annotation.Autowired
  private LegacyApprovalSourceDispatcher sourceDispatcher;
  private final ScheduledUnknownResolveStore store;
  private final ScheduledJobRunRepository runs;
  private final OperationTaskRepository tasks;
  private final AuditLogRepository audits;
  private final AuthorizationService authorization;
  private final EntityManager entities;
  private final ObjectMapper json;
  private final ScopeContextService scopes;
  public ScheduledUnknownResolveService(ScheduledUnknownResolveStore store, ScheduledJobRunRepository runs,
      OperationTaskRepository tasks, AuditLogRepository audits, AuthorizationService authorization,
      EntityManager entities, ObjectMapper json, ScopeContextService scopes) {
    this.store=store;this.runs=runs;this.tasks=tasks;this.audits=audits;
    this.authorization=authorization;this.entities=entities;this.json=json;this.scopes=scopes;
  }
  @Transactional(propagation=Propagation.REQUIRES_NEW,rollbackFor=Exception.class)
  public ScheduledJobRun resolve(ScheduledUnknownResolveIdentity identity,long id,long token,String outcome,String reason) {
    identity.requireCurrent();
    var tenantState=scopes.findTenantForLegacyApprovalRead(identity.tenant());
    if(tenantState.isEmpty() || !tenantState.get().acceptsRequests() || !tenantState.get().acceptsWrites())
      throw new org.springframework.security.access.AccessDeniedException("Permission denied");
    authorization.require(SecurityContextHolder.getContext().getAuthentication(),"config:write");
    ScheduledUnknownResolveRequest.runId(Long.toString(id));
    if (token<=0) throw ScheduledUnknownResolveException.invalid(TOKEN_RANGE);
    if (outcome==null || !Set.of("SUCCEEDED","FAILED","CANCELLED","CANCELLED_WITH_CHILD").contains(outcome)) throw ScheduledUnknownResolveException.invalid(OUTCOME_INVALID);
    ScheduledUnknownResolveRequest.validateReason(reason);
    long tenant=identity.tenant();
    var candidate=parent(tenant,id,false);
    var parent=parent(tenant,id,true);
    checkParent(parent,token);
    checkAnchor(candidate,parent);
    var definition=store.definition(tenant,parent.jobId());
    if (definition==null) throw conflict(JOB_MISSING);
    String observed=null,approval=null,classification="none";
    boolean export="EXPORT".equals(definition.taskType());
    if (export) {
      if (!"EXPORT".equals(parent.type())) throw conflict(ANCHOR_INVALID);
      if (parent.childId()==null || parent.childId()<=0) throw conflict(CHILD_ANCHOR_INVALID);
      var child=store.child(tenant,parent.childId());
      if (child==null) throw conflict(CHILD_NOT_IN_TENANT);
      observed=child.status();approval=child.approvalState();
      classification=classify(child);
      if (!Set.of("SUCCEEDED","FAILED").contains(outcome)) throw conflict(OUTCOME_NOT_ALLOWED);
      if ("ACTIVE".equals(classification)) throw conflict(CHILD_ACTIVE);
      if (!outcome.equals(classification)) throw conflict(OUTCOME_MISMATCH);
    } else {
      if (!Set.of("COMMAND","QUERY_REFRESH").contains(Objects.toString(definition.taskType(),"")) || "EXPORT".equals(parent.type())) throw conflict(ANCHOR_INVALID);
      classification=observeCommand(tenant,parent);
    }
    Instant now=Instant.now();
    int changed=export ? store.resolveExport(tenant,parent,outcome,now)
        : runs.resolveUnknown(id,tenant,token,outcome,"manual resolution: "+outcome+",anchor="+parent.type()+":"+parent.childId()+":"+classification,now);
    if (changed>1) throw new IllegalStateException("Resolution row invariant violated");
    if (changed==0) {
      var current=parent(tenant,id,true);checkParent(current,token);checkAnchor(parent,current);
      throw conflict(CAS_CONFLICT);
    }
    Map<String,Object> detail=new LinkedHashMap<>();
    detail.put("oldStatus","UNKNOWN");detail.put("newStatus",outcome);detail.put("token",token);
    detail.put("childType",parent.type());detail.put("childId",parent.childId());
    detail.put("observedStatus",observed);detail.put("approvalState",approval);
    detail.put("observationClass",classification);detail.put("reason",reason);
    detail.put("cancelRequestedPresent",parent.cancelRequested()!=null);detail.put("cancelIntentPreserved",true);
    String encoded;
    try { encoded=json.writeValueAsString(detail); } catch(JsonProcessingException e) { throw new IllegalStateException("Audit serialization failed",e); }
    if(encoded.length()>2000) throw new IllegalStateException("Audit exceeds bound");
    AuditLog audit=new AuditLog(identity.operator(),"SCHED_MANUAL_RESOLVE","scheduled-job-run:"+id,encoded);
    audit.setTenantId(tenant);audit.setGameId(definition.gameId());audit.setEnvironmentId(definition.environmentId());
    String trace=TenantContext.traceId();if(trace!=null && trace.length()<=100) audit.setTraceId(trace);
    audits.saveAndFlush(audit);
    if (export) {
      commitHooks.register(new LegacyApprovalHint(tenant,
          LegacyApprovalHint.Kind.MANUAL_RESOLVED, null, id, parent.jobId(), parent.childId(), LegacyApprovalHint.Change.UPDATED_ONE,
          LegacyApprovalHint.Outcome.valueOf(outcome)));
      if ("SUCCEEDED".equals(outcome))
        sourceDispatcher.afterCommit(new SucceededReceipt(tenant, parent.jobId(), id, parent.childId()));
      else
        sourceDispatcher.afterCommit(new FailedReceipt(tenant, parent.jobId(), id, parent.childId()));
    }
    entities.clear();
    return runs.findByTenantIdAndId(tenant,id).orElseThrow();
  }
  private ScheduledUnknownResolveStore.Parent parent(long tenant,long id,boolean lock) {
    var p=store.parent(tenant,id,lock);
    if(p==null) throw new ScheduledUnknownResolveException(404,NOT_FOUND);return p;
  }
  private void checkParent(ScheduledUnknownResolveStore.Parent p,long token) {
    if(!"UNKNOWN".equals(p.status())) throw conflict(PARENT_NOT_UNKNOWN);
    if(token<=0 || p.token()!=token) throw conflict(STALE_TOKEN);
  }
  private void checkAnchor(ScheduledUnknownResolveStore.Parent a,ScheduledUnknownResolveStore.Parent b) {
    if(a.jobId()!=b.jobId() || !Objects.equals(a.type(),b.type()) || !Objects.equals(a.childId(),b.childId())) throw conflict(ANCHOR_CHANGED);
  }
  private String classify(ScheduledUnknownResolveStore.Child c) {
    String status=c.status(),state=c.approvalState();
    if(status==null || state==null || !Set.of("PENDING_APPROVAL","PENDING","RUNNING","SUCCEEDED","FAILED","REJECTED","EXPIRED").contains(status)
        || !Set.of("PENDING","APPROVED","NOT_REQUIRED","REJECTED","EXPIRED").contains(state)) throw conflict(CHILD_STATE_UNRECOGNIZED);
    boolean execution=Set.of("APPROVED","NOT_REQUIRED").contains(state);
    boolean valid=switch(status) {case "PENDING_APPROVAL" -> "PENDING".equals(state);case "REJECTED" -> Set.of("REJECTED","EXPIRED").contains(state);default -> execution;};
    if(!valid) throw conflict(CHILD_STATE_INCONSISTENT);
    if(c.createdAt()==null) throw conflict(CHILD_METADATA_INVALID);
    return switch(status) {case "PENDING_APPROVAL","PENDING","RUNNING" -> "ACTIVE";case "SUCCEEDED" -> "SUCCEEDED";default -> "FAILED";};
  }
  private String observeCommand(long tenant,ScheduledUnknownResolveStore.Parent p) {
    if(p.childId()==null) return "none";
    if(!"COMMAND".equals(p.type())) return "UNREACHABLE";
    var task=tasks.findByTenantIdAndId(tenant,p.childId()).orElse(null);
    if(task==null || !Objects.equals(task.getTenantId(),tenant)) return "UNREACHABLE";
    if("SUCCEEDED".equals(task.getStatus())) return "SUCCESS";
    if(Set.of("MANUAL_REVIEW","DEAD_LETTER").contains(task.getStatus())) return "UNDECIDABLE";
    return CommandEngineService.TERMINAL.contains(task.getStatus()) ? "FAILURE":"ACTIVE";
  }
}
