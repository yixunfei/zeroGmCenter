package com.gmweb.repo;

import com.gmweb.model.ResourceVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface ResourceVersionRepository extends JpaRepository<ResourceVersion, Long> {
  List<ResourceVersion> findByTenantIdAndResourceIdOrderByVersionNumberDesc(Long tenantId, Long resourceId);
  Optional<ResourceVersion> findByTenantIdAndResourceIdAndVersionNumber(Long tenantId, Long resourceId, int versionNumber);
  Optional<ResourceVersion> findFirstByTenantIdAndResourceIdAndStatusOrderByVersionNumberDesc(Long tenantId, Long resourceId, String status);
  long countByTenantIdAndResourceId(Long tenantId, Long resourceId);
}
