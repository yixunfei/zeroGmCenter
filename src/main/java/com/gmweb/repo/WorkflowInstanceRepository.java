package com.gmweb.repo;

import com.gmweb.model.WorkflowInstance;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowInstanceRepository extends JpaRepository<WorkflowInstance, Long> {
  Optional<WorkflowInstance> findByTenantIdAndIdempotencyKey(Long tenantId, String key);
  Optional<WorkflowInstance> findByTenantIdAndId(Long tenantId, Long id);
  List<WorkflowInstance> findByTenantIdOrderByCreatedAtDesc(Long tenantId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select i from WorkflowInstance i where i.tenantId = :tenant and i.id = :id")
  Optional<WorkflowInstance> lockInstance(@Param("tenant") long tenant, @Param("id") long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select i from WorkflowInstance i where i.tenantId = :tenant and i.idempotencyKey = :key")
  Optional<WorkflowInstance> lockRequest(@Param("tenant") long tenant, @Param("key") String key);

  @Query("""
      select i.id as id, i.tenantId as tenantId from WorkflowInstance i where i.id > :after and
        (i.status in ('WAITING_COMMAND','COMMAND_REVIEW') or (i.status = 'PENDING' and i.businessType <> 'lifecycle-command'
          and (i.deadlineAt <= :now or exists (select t.id from WorkflowTask t where t.tenantId = i.tenantId and t.instanceId = i.id
            and t.nodeKey = i.currentNode and t.status in ('PENDING','ESCALATED') and (t.maxExecutionSeconds is not null
              or (i.runtimeMode = 'GRAPH' and t.escalateAfterSeconds is not null and t.escalatedAt is null))))))
      order by i.id
      """)
  List<ProgressCandidate> progressCandidates(@Param("after") long after, @Param("now") Instant now, Pageable page);

  interface ProgressCandidate {
    Long getId();
    Long getTenantId();
  }
}
