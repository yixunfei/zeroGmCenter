package com.gmweb.repo;
import com.gmweb.model.WorkflowDefinition;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface WorkflowDefinitionRepository extends JpaRepository<WorkflowDefinition,Long>{
  Optional<WorkflowDefinition> findByTenantIdAndWorkflowKeyAndVersion(Long tenantId,String key,int version);
  Optional<WorkflowDefinition> findByTenantIdAndId(long tenantId, long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select d from WorkflowDefinition d where d.tenantId = :tenant and d.workflowKey = :key and d.version = :version")
  Optional<WorkflowDefinition> lockVersion(@Param("tenant") long tenant, @Param("key") String key, @Param("version") int version);
  List<WorkflowDefinition> findByTenantId(Long tenantId);
  List<WorkflowDefinition> findByTenantIdOrderByWorkflowKeyAscVersionAsc(Long tenantId);
}
