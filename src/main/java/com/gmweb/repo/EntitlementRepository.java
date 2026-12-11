package com.gmweb.repo;

import com.gmweb.model.Entitlement;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface EntitlementRepository extends JpaRepository<Entitlement, Long> {
  Optional<Entitlement> findByTenantIdAndFeatureKey(Long tenantId, String featureKey);
  List<Entitlement> findByTenantIdOrderByFeatureKeyAsc(Long tenantId);
}
