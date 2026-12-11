package com.gmweb.repo;

import com.gmweb.model.ResourceReference;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface ResourceReferenceRepository extends JpaRepository<ResourceReference, Long> {
  List<ResourceReference> findByTenantIdAndResourceId(Long tenantId, Long resourceId);
  List<ResourceReference> findByTenantIdAndReferenceKey(Long tenantId, String referenceKey);
  List<ResourceReference> findByTenantIdAndResourceIdAndOptionalFalse(Long tenantId, Long resourceId);
  void deleteByTenantIdAndResourceId(Long tenantId, Long resourceId);
}
