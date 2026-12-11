package com.gmweb.repo;

import com.gmweb.model.DecryptionGrant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface DecryptionGrantRepository extends JpaRepository<DecryptionGrant, Long> {
  Optional<DecryptionGrant> findByTenantIdAndId(Long tenantId, Long id);
  List<DecryptionGrant> findByTenantIdOrderByCreatedAtDesc(Long tenantId);
  List<DecryptionGrant> findByTenantIdAndStatus(Long tenantId, String status);
  List<DecryptionGrant> findByTenantIdAndResourceKindAndGrantedToAndStatus(Long tenantId, String resourceKind,
      String grantedTo, String status);
}
