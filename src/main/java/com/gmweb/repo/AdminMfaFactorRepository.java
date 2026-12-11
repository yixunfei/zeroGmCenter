package com.gmweb.repo;

import com.gmweb.model.AdminMfaFactor;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface AdminMfaFactorRepository extends JpaRepository<AdminMfaFactor, Long> {
  List<AdminMfaFactor> findByTenantIdAndUserIdAndEnabledTrue(Long tenantId, Long userId);
  boolean existsByTenantIdAndUserIdAndEnabledTrueAndConfirmedTrue(Long tenantId, Long userId);
  Optional<AdminMfaFactor> findByTenantIdAndUserIdAndFactorType(Long tenantId, Long userId, String factorType);
  Optional<AdminMfaFactor> findByTenantIdAndId(Long tenantId, Long id);
}
