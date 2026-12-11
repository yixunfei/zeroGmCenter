package com.gmweb.repo;

import com.gmweb.model.LicenseKey;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface LicenseKeyRepository extends JpaRepository<LicenseKey, Long> {
  Optional<LicenseKey> findByTenantIdAndId(Long tenantId, Long id);
  Optional<LicenseKey> findByLicenseKey(String licenseKey);
  List<LicenseKey> findByTenantIdOrderByIssuedAtDesc(Long tenantId);
  List<LicenseKey> findByTenantIdAndStatus(Long tenantId, String status);
}
