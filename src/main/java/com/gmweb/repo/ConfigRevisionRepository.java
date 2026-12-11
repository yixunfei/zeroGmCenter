package com.gmweb.repo;

import com.gmweb.model.ConfigRevision;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface ConfigRevisionRepository extends JpaRepository<ConfigRevision, Long> {
  List<ConfigRevision> findByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(Long tenantId, String resourceKind, Long resourceId);
  Optional<ConfigRevision> findByTenantIdAndResourceKindAndResourceIdAndRevision(Long tenantId, String resourceKind, Long resourceId, long revision);
  Optional<ConfigRevision> findFirstByTenantIdAndResourceKindAndResourceIdOrderByRevisionDesc(Long tenantId, String resourceKind, Long resourceId);
  boolean existsByTenantIdAndResourceKindAndResourceIdAndPageReleaseCommandId(
      Long tenantId, String resourceKind, Long resourceId, Long pageReleaseCommandId);
  Optional<ConfigRevision> findFirstByTenantIdAndResourceKindAndResourceIdAndStageOrderByRevisionDesc(Long tenantId, String resourceKind, Long resourceId, String stage);
  long countByTenantIdAndResourceKindAndResourceId(Long tenantId, String resourceKind, Long resourceId);
}
