package com.gmweb.service;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

@Service
public class OutboxService {
  private final OutboxEventRepository repo; private final ObjectMapper mapper; private final AuditService audit;
  public OutboxService(OutboxEventRepository r,ObjectMapper m,AuditService a){repo=r;mapper=m;audit=a;}
  private long tenant(){return TenantContext.require();}
  @Transactional public OutboxEvent enqueue(String aggregateType,String aggregateId,String eventType,Object payload,String key,String actor,String traceId){if(key==null||key.isBlank())throw new IllegalArgumentException("outbox idempotency key is required");long t=tenant();return repo.findByTenantIdAndIdempotencyKey(t,key).orElseGet(()->{OutboxEvent e=new OutboxEvent();e.setTenantId(t);e.setAggregateType(aggregateType);e.setAggregateId(aggregateId);e.setEventType(eventType);e.setPayload(write(payload));e.setIdempotencyKey(key);e.setActor(actor);e.setTraceId(traceId);OutboxEvent saved=repo.save(e);audit.record(actor,"OUTBOX_ENQUEUED",aggregateType+":"+aggregateId,"eventType="+eventType+",outboxId="+saved.getId());return saved;});}
  public List<OutboxEvent> list(){return repo.findByTenantIdOrderByCreatedAtDesc(tenant());}
  String deliveryStatus(String key) { return repo.findByTenantIdAndIdempotencyKey(tenant(), key).map(OutboxEvent::getStatus).orElse(null); }
  @Transactional public boolean claim(long id,String worker){return repo.claim(id,worker,Instant.now().plusSeconds(60),Instant.now())==1;}
  @Transactional public OutboxEvent markPublished(long id){OutboxEvent e=repo.findById(id).orElseThrow();e.setStatus("PUBLISHED");e.setLeaseUntil(null);e.setUpdatedAt(Instant.now());return repo.save(e);}
  @Transactional public OutboxEvent markDeadLetter(long id,String error){OutboxEvent e=repo.findById(id).orElseThrow();e.setStatus("DEAD_LETTER");e.setLeaseUntil(null);if(error!=null)e.setLastError(error.substring(0,Math.min(1000,error.length())));e.setUpdatedAt(Instant.now());return repo.save(e);}
  @Transactional public OutboxEvent markFailure(long id,String error,int maxAttempts){OutboxEvent e=repo.findById(id).orElseThrow();int n=e.getAttemptCount()+1;e.setAttemptCount(n);e.setLastError(error==null?"delivery failed":error.substring(0,Math.min(1000,error.length())));e.setStatus(n>=maxAttempts?"DEAD_LETTER":"RETRY_WAIT");e.setNextAttemptAt(Instant.now().plusSeconds(Math.min(3600,1L<<Math.min(10,n))));e.setUpdatedAt(Instant.now());return repo.save(e);}
  private String write(Object p){try{return mapper.writeValueAsString(p);}catch(Exception e){throw new IllegalArgumentException("outbox payload is invalid");}}
}
