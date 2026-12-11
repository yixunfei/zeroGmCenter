package com.gmweb.repo;

import com.gmweb.model.QueryDefinition;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface QueryDefinitionRepository extends JpaRepository<QueryDefinition, Long> {
  Optional<QueryDefinition> findByTenantIdAndId(Long tenantId, Long id);
  Optional<QueryDefinition> findByTenantIdAndQueryKey(Long tenantId, String queryKey);
  List<QueryDefinition> findByQueryKey(String queryKey);
  List<QueryDefinition> findByTenantIdOrderByQueryKeyAsc(Long tenantId);
  List<QueryDefinition> findByTenantIdAndStatus(Long tenantId, String status);
}
