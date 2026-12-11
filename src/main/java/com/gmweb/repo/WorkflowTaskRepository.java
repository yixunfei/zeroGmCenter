package com.gmweb.repo;
import com.gmweb.model.*; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface WorkflowTaskRepository extends JpaRepository<WorkflowTask,Long>{
  List<WorkflowTask> findByTenantIdAndInstanceIdOrderByIdAsc(Long tenantId,Long instanceId);
  Optional<WorkflowTask> findByTenantIdAndId(Long tenantId,Long id);
  Optional<WorkflowTask> findByTenantIdAndCommandTaskId(Long tenantId,Long commandTaskId);
  List<WorkflowTask> findByTenantIdAndInstanceIdAndStatus(Long tenantId,Long instanceId,String status);
  List<WorkflowTask> findByTenantIdAndStatus(Long tenantId,String status);

}
