package com.gmweb.repo;

import com.gmweb.model.ResourceDefinition;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface ResourceDefinitionRepository extends JpaRepository<ResourceDefinition, Long> {
  Optional<ResourceDefinition> findByTenantIdAndId(Long tenantId, Long id);
  Optional<ResourceDefinition> findByTenantIdAndResourceKey(Long tenantId, String resourceKey);
  List<ResourceDefinition> findByTenantIdOrderByResourceKeyAsc(Long tenantId);
  Page<ResourceDefinition> findByTenantIdAndKind(Long tenantId, String kind, Pageable pageable);
  List<ResourceDefinition> findByTenantIdAndKindAndStatus(Long tenantId, String kind, String status);
  long countByTenantIdAndKind(Long tenantId, String kind);
}
